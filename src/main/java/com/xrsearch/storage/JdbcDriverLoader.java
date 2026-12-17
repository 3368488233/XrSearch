package com.xrsearch.storage;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.Driver;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipFile;
import java.nio.file.AtomicMoveNotSupportedException;

/**
 * JDBC 驱动隔离加载器。
 * <p>
 * 驱动以独立 jar 内嵌在插件 jar 的 {@code lib/} 目录，运行时释放到
 * {@code plugins/XrSearch/lib/}，再用独立 URLClassLoader 加载。
 * 这样插件主类路径中不会出现 {@code org.h2} / {@code com.mysql}，
 * 避免与其它插件或服务端自带的同名驱动版本冲突；同时 H2 的
 * {@code data.zip}、MySQL 的 ServiceLoader 资源仍由驱动自己的 jar 提供。
 * <p>
 * 连接统一走 {@link Driver#connect(String, java.util.Properties)}，不依赖
 * {@link java.sql.DriverManager} 的调用方类加载器可见性判断，也不把驱动注册到全局。
 */
final class JdbcDriverLoader {

    private final JavaPlugin plugin;
    private final String resourceName;
    private final String fileName;
    private final String driverClass;
    private URLClassLoader loader;
    private Driver driver;

    JdbcDriverLoader(JavaPlugin plugin, String resourceName, String fileName, String driverClass) {
        this.plugin = plugin;
        this.resourceName = resourceName;
        this.fileName = fileName;
        this.driverClass = driverClass;
    }

    /** 释放并加载驱动；失败时抛出带可操作信息的异常，由调用方明确降级。 */
    Driver load() throws Exception {
        close();
        File jar = ensureJar();
        URLClassLoader classLoader = new IsolatedDriverClassLoader(
                new URL[]{jar.toURI().toURL()}, JdbcDriverLoader.class.getClassLoader());
        try {
            Class<?> type = Class.forName(driverClass, true, classLoader);
            Object instance = type.getDeclaredConstructor().newInstance();
            if (!(instance instanceof Driver)) {
                throw new IllegalStateException(driverClass + " 未实现 java.sql.Driver");
            }
            this.loader = classLoader;
            this.driver = (Driver) instance;
            return this.driver;
        } catch (Exception failure) {
            try {
                classLoader.close();
            } catch (IOException ignored) {
                // 保留原始异常
            }
            throw failure;
        }
    }

    /** 关闭类加载器；连接池必须先关闭，避免仍有连接持有驱动类。 */
    void close() {
        driver = null;
        if (loader != null) {
            try {
                loader.close();
            } catch (IOException ignored) {
                // 关服路径不再抛出，避免掩盖真正的保存错误
            }
            loader = null;
        }
    }

    private File ensureJar() throws IOException {
        File directory = new File(plugin.getDataFolder(), "lib");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("无法创建驱动目录: " + directory.getAbsolutePath());
        }
        File target = new File(directory, fileName);
        if (target.isFile() && target.length() > 0L && isValidZip(target)) {
            return target;
        }
        if (target.exists() && !target.delete() && target.exists()) {
            throw new IOException("无法替换损坏的驱动文件: " + target.getAbsolutePath());
        }
        InputStream input = plugin.getResource(resourceName);
        if (input == null) {
            throw new IOException("插件 jar 缺少驱动资源 " + resourceName);
        }
        File temp = File.createTempFile(fileName + ".", ".tmp", directory);
        OutputStream output = null;
        try {
            output = new FileOutputStream(temp);
            byte[] buffer = new byte[8192];
            int read;
            long total = 0L;
            while ((read = input.read(buffer)) >= 0) {
                output.write(buffer, 0, read);
                total += read;
            }
            output.flush();
            if (total <= 0L) {
                throw new IOException("驱动资源为空: " + resourceName);
            }
        } finally {
            try {
                input.close();
            } catch (IOException ignored) {
                // 忽略
            }
            if (output != null) {
                try {
                    output.close();
                } catch (IOException ignored) {
                    // 忽略
                }
            }
        }
        if (!isValidZip(temp)) {
            if (temp.exists() && !temp.delete()) {
                temp.deleteOnExit();
            }
            throw new IOException("驱动资源不是有效 jar: " + resourceName);
        }
        try {
            Files.move(temp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            if (temp.exists() && !temp.delete()) {
                temp.deleteOnExit();
            }
        }
        return target;
    }

    /**
     * 子优先加载器：插件类路径或服务端若碰巧带有同包驱动，也强制使用内嵌 jar 的版本。
     * 资源同样子优先，保证 H2 的 data.zip、MySQL 的 services 文件来自驱动自身。
     */
    private static final class IsolatedDriverClassLoader extends URLClassLoader {

        private static final String[] DRIVER_PREFIXES = {"org.h2.", "com.mysql."};

        private IsolatedDriverClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        private static boolean isDriverClass(String name) {
            for (String prefix : DRIVER_PREFIXES) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isDriverResource(String name) {
            return name.startsWith("org/h2/") || name.startsWith("com/mysql/")
                    || name.startsWith("META-INF/services/java.sql.Driver");
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null && isDriverClass(name)) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException ignored) {
                        // 交给父加载器给出标准异常
                    }
                }
                if (loaded == null) {
                    loaded = super.loadClass(name, false);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }

        @Override
        public URL getResource(String name) {
            if (isDriverResource(name)) {
                URL own = findResource(name);
                if (own != null) {
                    return own;
                }
            }
            return super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (!isDriverResource(name)) {
                return super.getResources(name);
            }
            List<URL> combined = new ArrayList<URL>();
            Enumeration<URL> own = findResources(name);
            while (own.hasMoreElements()) {
                combined.add(own.nextElement());
            }
            Enumeration<URL> parent = super.getResources(name);
            while (parent.hasMoreElements()) {
                URL url = parent.nextElement();
                if (!combined.contains(url)) {
                    combined.add(url);
                }
            }
            return Collections.enumeration(combined);
        }
    }

    private static boolean isValidZip(File file) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(file);
            return true;
        } catch (IOException ignored) {
            return false;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                    // 忽略
                }
            }
        }
    }
}
