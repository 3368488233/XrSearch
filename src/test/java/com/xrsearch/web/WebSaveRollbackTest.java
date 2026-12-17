package com.xrsearch.web;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** P1-10：网页保存必须拒绝悬空/循环引用；写入后重载失败必须回滚正式文件。 */
class WebSaveRollbackTest {
    private static final String TOKEN = "rollback-token-1234567890";

    private static SettingsSnapshot snapshot() {
        return TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override public void customize(Settings settings) {
                settings.webEditorEnabled = true;
                settings.webEditorBind = "127.0.0.1";
                settings.webEditorAllowRemote = false;
                settings.webEditorToken = TOKEN;
                settings.webEditorPort = 0;
                settings.webEditorPublicUrl = "";
            }
        });
    }

    private static Thread pumpTasks() {
        final Set<Integer> ran = new HashSet<Integer>();
        Thread pump = new Thread(new Runnable() {
            @Override public void run() {
                long deadline = System.currentTimeMillis() + 8000L;
                while (System.currentTimeMillis() < deadline && !Thread.currentThread().isInterrupted()) {
                    for (FakeScheduler.Task task : FakeBukkit.scheduler().tasks()) {
                        if (ran.add(task.id)) {
                            task.run();
                        }
                    }
                    try {
                        Thread.sleep(2L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }, "xrs-web-save-pump");
        pump.setDaemon(true);
        pump.start();
        return pump;
    }

    private static final class Result {
        int status;
        String body;
    }

    private static Result post(int port, String path, String body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection)
                new URL("http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("POST");
        connection.setRequestProperty("X-Token", TOKEN);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(15000);
        connection.setDoOutput(true);
        OutputStream out = connection.getOutputStream();
        out.write(body.getBytes(StandardCharsets.UTF_8));
        out.close();
        Result result = new Result();
        result.status = connection.getResponseCode();
        InputStream stream = result.status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (stream != null) {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[1024];
            int n;
            while ((n = stream.read(chunk)) > 0) {
                buffer.write(chunk, 0, n);
            }
            stream.close();
            result.body = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
        connection.disconnect();
        return result;
    }

    private static String withCollections(String name, String... refs) {
        StringBuilder yaml = new StringBuilder(TestFixtures.simpleTable(name, Material.DIAMOND, 10));
        if (refs.length > 0) {
            yaml.append("collections:\n");
            for (String ref : refs) {
                yaml.append("- \"").append(ref).append("\"\n");
            }
        }
        return yaml.toString();
    }

    @Test
    void rejectsDanglingAndCyclicCollectionsWithoutTouchingDisk(@TempDir Path dir) throws Exception {
        FakeBukkit.install();
        FakeBukkit.scheduler().clear();
        WebEditorServer server = null;
        Thread pump = null;
        try {
            TestFixtures.writeLootTable(dir, "a", withCollections("a"));
            TestFixtures.writeLootTable(dir, "b", withCollections("b", "a"));
            XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot());
            plugin.getLootManager().loadAll();
            server = new WebEditorServer(plugin);
            server.start();
            int port = URI.create(server.url()).getPort();
            pump = pumpTasks();
            Path aFile = dir.resolve("loot").resolve("a.yml");
            byte[] original = Files.readAllBytes(aFile);

            Result dangling = post(port, "/api/table?name=a", withCollections("a", "missing_table"));
            assertEquals(400, dangling.status, "悬空 collections 引用必须拒绝: " + dangling.body);
            assertArrayEquals(original, Files.readAllBytes(aFile), "校验失败不得改动磁盘文件");

            Result cycle = post(port, "/api/table?name=a", withCollections("a", "b"));
            assertEquals(400, cycle.status, "跨表循环引用必须拒绝: " + cycle.body);
            assertArrayEquals(original, Files.readAllBytes(aFile), "循环引用不得改动磁盘文件");

            Result self = post(port, "/api/table?name=a", withCollections("a", "a"));
            assertEquals(200, self.status, "自引用保持既有语义放行: " + self.body);
            assertTrue(new String(Files.readAllBytes(aFile), StandardCharsets.UTF_8).contains("collections:"));
        } finally {
            if (pump != null) {
                pump.interrupt();
            }
            if (server != null) {
                server.stop();
            }
            FakeBukkit.uninstall();
        }
    }

    @Test
    void reloadFailureRestoresOldFileAndReturns500(@TempDir Path dir) throws Exception {
        FakeBukkit.install();
        FakeBukkit.scheduler().clear();
        WebEditorServer server = null;
        Thread pump = null;
        try {
            TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 120));
            final XrSearchContext real = TestFixtures.createPlugin(dir, snapshot());
            real.getLootManager().loadAll();
            final Path file = dir.resolve("loot").resolve("civilian.yml");
            final byte[] before = Files.readAllBytes(file);
            // 包一层代理：保存前所有读取正常；一旦进入重载阶段让 closeEditorViews 抛错，模拟运行期重载失败。
            XrSearchContext failingReload = (XrSearchContext) Proxy.newProxyInstance(
                    XrSearchContext.class.getClassLoader(), new Class<?>[]{XrSearchContext.class},
                    new InvocationHandler() {
                        @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                            if ("closeEditorViews".equals(method.getName())) {
                                throw new IllegalStateException("simulated reload failure");
                            }
                            try {
                                return method.invoke(real, args);
                            } catch (InvocationTargetException wrapped) {
                                throw wrapped.getCause();
                            }
                        }
                    });
            server = new WebEditorServer(failingReload);
            server.start();
            int port = URI.create(server.url()).getPort();
            pump = pumpTasks();

            String edited = TestFixtures.simpleTable("civilian", Material.GOLD_INGOT, 999);
            Result result = post(port, "/api/table?name=civilian", edited);
            assertEquals(500, result.status, "重载失败必须返回 500: " + result.body);
            assertTrue(result.body.contains("已回滚"), "错误信息应说明已回滚: " + result.body);
            assertArrayEquals(before, Files.readAllBytes(file), "磁盘必须恢复旧配置");
            String current = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            assertTrue(current.contains("DIAMOND") && current.contains("120"), "旧配置内容必须完整恢复");
        } finally {
            if (pump != null) {
                pump.interrupt();
            }
            if (server != null) {
                server.stop();
            }
            FakeBukkit.uninstall();
        }
    }
}
