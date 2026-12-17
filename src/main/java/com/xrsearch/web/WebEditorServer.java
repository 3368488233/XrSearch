package com.xrsearch.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.loot.LootTable;
import com.xrsearch.util.FileUtil;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.Collection;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Locale;

/**
 * 内置网页编辑器。
 * <p>
 * 使用 JDK 自带的 com.sun.net.httpserver，不额外依赖任何 Web 框架。
 * 默认只监听 127.0.0.1，通过 token 保护；支持读取/保存 loot/*.yml 并热重载。
 */
public final class WebEditorServer {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private final XrSearchContext plugin;
    private HttpServer server;
    private ExecutorService executor;
    private String token;
    private int port;
    /** 实际绑定地址（可能因为 allow-remote=false 被强制改为回环），Host 校验与 URL 都必须用它 */
    private volatile String boundHost = "127.0.0.1";
    /** editor.html 只在启动时从 jar 读一次，之后直接复用，避免每次打开页面都解压资源 */
    private volatile String htmlPage;
    /** 表列表 JSON 缓存；LootManager 的 revision 变化（重载/保存/删除）时自动失效 */
    private volatile String tablesJsonCache;
    private volatile long tablesJsonRevision = -1L;
    private volatile boolean generatedToken = false;
    /** token 留空时在本次进程内复用；/xrs reload 不应让已打开的网页立刻失效。 */
    private static volatile String sharedGeneratedToken;
    /** token 校验失败限流与临时锁定，按客户端地址隔离。 */
    private final TokenAuthThrottle authThrottle = new TokenAuthThrottle();
    /** /api/reload 重载限流：单 IP 每分钟最多 6 次，防止持 token 的客户端反复触发主线程重载。 */
    private final ReloadThrottle reloadThrottle = new ReloadThrottle();

    public WebEditorServer(XrSearchContext plugin) {
        this.plugin = plugin;
    }

    public void start() {
        if (!plugin.getSettings().webEditorEnabled) {
            return;
        }
        String bind = plugin.getSettings().webEditorBind;
        boolean loopback = "127.0.0.1".equals(bind) || "localhost".equalsIgnoreCase(bind) || "::1".equals(bind);
        if (!loopback && !plugin.getSettings().webEditorAllowRemote) {
            plugin.getLogger().warning("web-editor.bind 不是本机地址，但 allow-remote=false，已强制改为 127.0.0.1。");
            bind = "127.0.0.1";
            loopback = true;
        }
        this.boundHost = bind;
        String configuredToken = plugin.getSettings().webEditorToken == null
                ? "" : plugin.getSettings().webEditorToken.trim();
        boolean generated = configuredToken.isEmpty();
        this.generatedToken = generated;
        boolean freshToken = false;
        if (generated) {
            synchronized (WebEditorServer.class) {
                if (sharedGeneratedToken == null) {
                    sharedGeneratedToken = randomToken();
                    freshToken = true;
                }
                this.token = sharedGeneratedToken;
            }
        } else {
            this.token = configuredToken;
        }
        if (!loopback && this.token.length() < 16) {
            plugin.getLogger().warning("网页编辑器监听外网时 token 至少需要 16 个字符，已拒绝启动。请设置更长的 web-editor.token。");
            return;
        }
        if (generated && freshToken) {
            plugin.getLogger().warning("web-editor.token 为空，已为本次运行生成临时随机 token（进程重启后会变化）。");
        } else if (generated) {
            plugin.getLogger().info("web-editor.token 为空，沿用本次运行已生成的临时 token。");
        }
        this.htmlPage = readResource("web/editor.html");
        if (this.htmlPage == null) {
            plugin.getLogger().warning("网页编辑器缺少 web/editor.html，页面将返回 500（游戏内功能不受影响）。");
        }
        try {
            server = HttpServer.create(new InetSocketAddress(bind, plugin.getSettings().webEditorPort), 0);
            server.createContext("/", new Handler());
            executor = Executors.newFixedThreadPool(2);
            server.setExecutor(executor);
            server.start();
            int port = server.getAddress().getPort();
            this.port = port;
            // 常规启动日志不打印 token；自动生成时仅打印一次含 token 的本机访问地址。
            plugin.getLogger().info("网页编辑器已启动: http://" + bind + ":" + port
                    + "/" + (token.isEmpty() ? "" : "（token 已设置，访问时请附加 ?token=...）"));
            if (generatedToken && freshToken) {
                // 日志只写脱敏地址与不可逆指纹；完整 token 仅通过 /xrs editor 私聊发给管理员。
                plugin.getLogger().warning("本次临时访问地址：http://" + bind + ":" + port
                        + "/（token 已隐藏，指纹 " + tokenFingerprint(token) + "；请在游戏内执行 /xrs editor 查看完整地址）");
            }
        } catch (Throwable exception) {
            plugin.getLogger().warning("网页编辑器启动失败（不影响游戏内功能）: "
                    + redact(exception.getMessage(), token));
            stop();
        }
    }

    /** 当前是否真的在监听（端口冲突/绑定失败时返回 false）。 */
    public boolean isRunning() {
        return server != null;
    }

    public void stop() {
        if (server != null) {
            try {
                server.stop(0);
            } catch (Throwable failure) {
                plugin.getLogger().warning("停止网页编辑器监听失败: " + failure.getMessage());
            }
            server = null;
        }
        if (executor != null) {
            try {
                executor.shutdownNow();
            } catch (Throwable failure) {
                plugin.getLogger().warning("停止网页编辑器线程池失败: " + failure.getMessage());
            }
            executor = null;
        }
        port = 0;
    }

    /**
     * 返回已启动的网页编辑器基地址（不含 token）；未启动时返回 null。
     * 优先使用 web-editor.public-url，方便反代/端口映射服。
     * 公开日志、状态命令与测试只能使用本方法或 {@link #redactedUrl()}。
     */
    public String url() {
        if (server == null || port <= 0) {
            return null;
        }
        String base = plugin.getSettings().webEditorPublicUrl;
        if (base == null || base.trim().isEmpty()) {
            String host = boundHost;
            if ("0.0.0.0".equals(host) || "::".equals(host)) {
                host = "127.0.0.1";
            }
            // IPv6 字面量必须加方括号，否则 "http://::1:8765" 不是合法 URL。
            if (host != null && host.indexOf(':') >= 0 && !host.startsWith("[")) {
                host = "[" + host + "]";
            }
            base = "http://" + host + ":" + port + "/";
        }
        return base.trim();
    }

    /** 供 /xrs editor 命令私聊给有权限管理员的完整访问地址；不得写入日志或状态输出。 */
    public String authenticatedUrl() {
        String base = url();
        if (base == null || token == null || token.isEmpty()) {
            return base;
        }
        String encoded;
        try {
            encoded = java.net.URLEncoder.encode(token, "UTF-8");
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:189", t);
            return base;
        }
        return base + (base.indexOf('?') >= 0 ? "&" : "?") + "token=" + encoded;
    }

    /** 脱敏地址：仅含基地址与 token 的不可逆指纹，可安全写入日志/状态命令。 */
    public String redactedUrl() {
        String base = url();
        if (base == null) {
            return null;
        }
        if (token == null || token.isEmpty()) {
            return base;
        }
        return base + "（token 已隐藏，指纹 " + tokenFingerprint(token) + "）";
    }

    /** token 的 SHA-256 前 12 位十六进制指纹，只用于日志关联，不可反推 token。 */
    static String tokenFingerprint(String value) {
        if (value == null || value.isEmpty()) {
            return "none";
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(UTF8));
            StringBuilder builder = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                builder.append(String.format("%02x", digest[i] & 0xff));
            }
            return builder.toString();
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:220", t);
            return "unknown";
        }
    }

    /** 日志脱敏：抹掉明文 token 以及任意 token=... / X-Token 片段。 */
    static String redact(String message, String secret) {
        if (message == null) {
            return "未知错误";
        }
        String value = message;
        if (secret != null && !secret.isEmpty()) {
            value = value.replace(secret, "[REDACTED]");
            try {
                value = value.replace(java.net.URLEncoder.encode(secret, "UTF-8"), "[REDACTED]");
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:235", t);
                // 极旧 JVM 不会发生
            }
        }
        return value.replaceAll("(?i)([?&]token=)[^&\\s]+", "$1[REDACTED]")
                .replaceAll("(?i)(X-Token\\s*[:=]\\s*)[^\\s,;]+", "$1[REDACTED]");
    }

    private boolean authorized(HttpExchange exchange) {
        if (token == null || token.isEmpty()) {
            return true;
        }
        // 优先读 X-Token 头：URL query 会进入访问日志/浏览器历史/代理日志；query 仅保留兼容旧链接。
        String supplied = suppliedToken(exchange.getRequestHeaders().getFirst("X-Token"),
                query(exchange, "token"));
        if (supplied == null || supplied.length() > 256) {
            return false;
        }
        // 常量时间比较，避免通过响应时间逐字符猜测 token。
        return java.security.MessageDigest.isEqual(
                token.getBytes(UTF8), supplied.getBytes(UTF8));
    }

    /** 纯函数：X-Token 头优先，缺失时才回退 URL query。 */
    static String suppliedToken(String header, String queryToken) {
        if (header != null && !header.trim().isEmpty()) {
            return header.trim();
        }
        return queryToken;
    }

    private static String clientKey(HttpExchange exchange) {
        try {
            InetAddress address = exchange.getRemoteAddress().getAddress();
            return address == null ? "unknown" : address.getHostAddress();
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:270", t);
            return "unknown";
        }
    }

    /**
     * 防止 DNS Rebinding：只要监听在本机回环地址，就必须使用回环 Host，
     * 即使携带了 token 也不能接受伪造 Host，避免恶意网页借浏览器改本机配置。
     * 监听公网时 Host 可能是反代域名，无法穷举；此时由 token 承担认证。
     */
    private boolean hostAllowed(HttpExchange exchange) {
        return hostAllowed(exchange.getRequestHeaders().getFirst("Host"), boundHost);
    }

    /** 纯函数：验证 Host 头是否与实际绑定地址匹配；便于单元测试。 */
    static boolean hostAllowed(String host, String bind) {
        if (host == null || host.trim().isEmpty()) {
            return false;
        }
        String value = host.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            value = end > 0 ? value.substring(0, end + 1) : value;
        } else {
            int colon = value.lastIndexOf(':');
            if (colon > 0) {
                value = value.substring(0, colon);
            }
        }
        boolean loopback = "127.0.0.1".equals(bind)
                || "localhost".equalsIgnoreCase(bind) || "::1".equals(bind);
        if (loopback) {
            return "127.0.0.1".equals(value) || "localhost".equals(value) || "[::1]".equals(value);
        }
        return true;
    }

    private boolean originAllowed(HttpExchange exchange) {
        return originAllowed(exchange.getRequestHeaders().getFirst("Origin"),
                exchange.getRequestHeaders().getFirst("Host"));
    }

    /** 纯函数：Origin 必须与当前 Host 同源；无 Origin 的非浏览器请求放行。 */
    static boolean originAllowed(String origin, String host) {
        if (origin == null || origin.trim().isEmpty()) {
            return true;
        }
        if (host == null) {
            return false;
        }
        String expectedHttp = "http://" + host;
        String expectedHttps = "https://" + host;
        String value = origin.trim();
        return expectedHttp.equalsIgnoreCase(value) || expectedHttps.equalsIgnoreCase(value);
    }

    private static final java.security.SecureRandom TOKEN_RANDOM = new java.security.SecureRandom();

    /** 生成 192 位 URL 安全随机 token；不依赖可预测的伪随机数。 */
    private static String randomToken() {
        byte[] bytes = new byte[24];
        TOKEN_RANDOM.nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private final class Handler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) {
            try {
                String client = clientKey(exchange);
                long now = System.currentTimeMillis();
                long retryAfter = authThrottle.retryAfterMillis(client, now);
                if (retryAfter > 0L) {
                    long seconds = Math.max(1L, (retryAfter + 999L) / 1000L);
                    exchange.getResponseHeaders().set("Retry-After", String.valueOf(seconds));
                    send(exchange, 429, "text/plain; charset=UTF-8",
                            "token 校验失败次数过多，请稍后再试");
                    return;
                }
                if (!authorized(exchange)) {
                    authThrottle.recordFailure(client, now);
                    send(exchange, 403, "text/plain; charset=UTF-8",
                            "需要 token。访问地址示例：/?token=你的token");
                    return;
                }
                authThrottle.recordSuccess(client);
                // 防止 DNS Rebinding / 跨站表单：浏览器请求的 Host 与 Origin 必须和实际访问地址一致。
                // 本机无 token 模式下只接受 loopback Host，避免恶意网页借浏览器改写本机战利品表。
                if (!hostAllowed(exchange) || !originAllowed(exchange)) {
                    send(exchange, 403, "text/plain; charset=UTF-8", "Host/Origin 校验失败");
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                if ("/".equals(path) || "/index.html".equals(path)) {
                    serveHtml(exchange);
                    return;
                }
                if ("/api/tables".equals(path)) {
                    listTables(exchange);
                    return;
                }
                if ("/api/table".equals(path)) {
                    handleTable(exchange);
                    return;
                }
                if ("/api/reload".equals(path)) {
                    if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                        send(exchange, 405, "text/plain; charset=UTF-8", "请使用 POST");
                        return;
                    }
                    long reloadRetryAfter = reloadThrottle.tryAcquire(client, System.currentTimeMillis());
                    if (reloadRetryAfter > 0L) {
                        long seconds = Math.max(1L, (reloadRetryAfter + 999L) / 1000L);
                        exchange.getResponseHeaders().set("Retry-After", String.valueOf(seconds));
                        send(exchange, 429, "text/plain; charset=UTF-8", "重载过于频繁，请稍后再试");
                        return;
                    }
                    if (!reloadTablesAndWait()) {
                        send(exchange, 503, "text/plain; charset=UTF-8", "服务器繁忙，请稍后重试");
                        return;
                    }
                    send(exchange, 200, "text/plain; charset=UTF-8", "OK");
                    return;
                }
                send(exchange, 404, "text/plain; charset=UTF-8", "Not Found");
            } catch (Throwable exception) {
                plugin.getLogger().warning("网页编辑器请求失败: " + redact(exception.getMessage(), token));
                try {
                    // 不把异常堆栈/本机路径回显给浏览器，避免泄露部署信息。
                    send(exchange, 500, "text/plain; charset=UTF-8", "服务器错误");
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:400", t);
                    // 忽略
                }
            } finally {
                try {
                    exchange.close();
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:406", t);
                    // 忽略
                }
            }
        }
    }

    private void serveHtml(HttpExchange exchange) throws Exception {
        String page = htmlPage;
        if (page == null) {
            send(exchange, 500, "text/plain; charset=UTF-8", "缺少 web/editor.html");
            return;
        }
        send(exchange, 200, "text/html; charset=UTF-8", page);
    }

    /** 从 jar 读取文本资源；失败返回 null，不抛到请求线程 */
    private String readResource(String path) {
        InputStream input = null;
        try {
            input = plugin.getResource(path);
            if (input == null) {
                return null;
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while ((read = input.read(chunk)) >= 0) {
                buffer.write(chunk, 0, read);
            }
            return new String(buffer.toByteArray(), UTF8);
        } catch (Throwable exception) {
            plugin.getLogger().warning("读取网页资源失败: " + path + " - " + exception.getMessage());
            return null;
        } finally {
            if (input != null) {
                try {
                    input.close();
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:444", t);
                    // 忽略
                }
            }
        }
    }

    /**
     * 战利品表列表。
     * 默认返回 JSON（文件名 + 中文显示名 + 条目数），编辑器左侧按中文名展示；
     * 旧脚本可加 {@code ?format=text} 继续拿到每行一个表名的纯文本。
     */
    private synchronized void listTables(HttpExchange exchange) throws Exception {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "text/plain; charset=UTF-8", "请使用 GET");
            return;
        }
        if ("text".equalsIgnoreCase(query(exchange, "format"))) {
            Collection<LootTable> all = plugin.getLootManager().getTables();
            StringBuilder plain = new StringBuilder(all.size() * 20);
            for (LootTable table : all) {
                plain.append(table.getName()).append('\n');
            }
            send(exchange, 200, "text/plain; charset=UTF-8", plain.toString());
            return;
        }
        long revision = plugin.getLootManager().getRevision();
        String cached = tablesJsonCache;
        if (cached != null && tablesJsonRevision == revision) {
            send(exchange, 200, "application/json; charset=UTF-8", cached);
            return;
        }
        Collection<LootTable> tables = plugin.getLootManager().getTables();
        StringBuilder builder = new StringBuilder(64 + 96 * tables.size());
        builder.append('[');
        boolean first = true;
        for (LootTable table : tables) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            builder.append("{\"name\":\"").append(jsonEscape(table.getName()))
                    .append("\",\"display\":\"").append(jsonEscape(table.plainName()))
                    .append("\",\"entries\":").append(table.getEntries().size())
                    .append('}');
        }
        builder.append(']');
        String json = builder.toString();
        tablesJsonCache = json;
        tablesJsonRevision = revision;
        send(exchange, 200, "application/json; charset=UTF-8", json);
    }

    /** 最小 JSON 字符串转义：引号、反斜杠与控制字符；中文按 UTF-8 原样输出。 */
    private static String jsonEscape(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    builder.append("\\\"");
                    break;
                case '\\':
                    builder.append("\\\\");
                    break;
                case '\n':
                    builder.append("\\n");
                    break;
                case '\r':
                    builder.append("\\r");
                    break;
                case '\t':
                    builder.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        builder.append(String.format("\\u%04x", (int) c));
                    } else {
                        builder.append(c);
                    }
            }
        }
        return builder.toString();
    }

    // 同一个网页进程只有两个工作线程；串行化读写，避免两个保存请求同时校验/覆盖同一张表。
    private synchronized void handleTable(HttpExchange exchange) throws Exception {
        String name = query(exchange, "name");
        if (name == null || name.trim().isEmpty() || name.length() > 64) {
            send(exchange, 400, "text/plain; charset=UTF-8", "缺少 name 或表名过长");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(name);
        if (table == null) {
            send(exchange, 404, "text/plain; charset=UTF-8", "战利品表不存在: " + name);
            return;
        }
        // 固定本次请求看到的表名；校验/写盘期间若发生 /xrs rename，必须拒绝旧原文。
        final String expectedName = table.getName();
        File file = plugin.getLootManager().fileOf(expectedName);
        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            if (!file.isFile()) {
                send(exchange, 404, "text/plain; charset=UTF-8", "文件不存在");
                return;
            }
            if (file.length() > 2L * 1024L * 1024L) {
                send(exchange, 413, "text/plain; charset=UTF-8", "表文件超过 2MB 限制");
                return;
            }
            byte[] content = Files.readAllBytes(file.toPath());
            send(exchange, 200, "text/yaml; charset=UTF-8", new String(content, UTF8));
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "text/plain; charset=UTF-8", "请使用 GET 或 POST");
            return;
        }
        String body;
        try {
            body = readBody(exchange, 2 * 1024 * 1024);
        } catch (IllegalArgumentException tooLarge) {
            // 请求体超限属于客户端错误，不能落到统一异常分支返回 500。
            send(exchange, 413, "text/plain; charset=UTF-8", "内容超过 2MB 限制");
            return;
        }
        try {
            // 先用 SnakeYAML 安全模式做纯语法检查。Bukkit 的 YamlConfiguration
            // 在解析失败时会由服务端日志系统打印整段异常栈，网页用户提交坏 YAML
            // 不应该污染控制台；语法通过后再交给 Bukkit 做配置语义读取。
            // 1.8 与 1.20+ 服务端内置的 SnakeYAML 构造器签名不同，用反射兼容两层 API。
            Object syntax = parseSafeYaml(body);
            if (!(syntax instanceof java.util.Map)) {
                send(exchange, 400, "text/plain; charset=UTF-8", "YAML 顶层必须是键值映射");
                return;
            }
            YamlConfiguration configuration = YamlConfiguration.loadConfiguration(new StringReader(body));
            if (configuration.getKeys(false).isEmpty()) {
                send(exchange, 400, "text/plain; charset=UTF-8", "YAML 为空或格式错误");
                return;
            }
        } catch (Throwable exception) {
            send(exchange, 400, "text/plain; charset=UTF-8",
                    "YAML 格式错误，请检查缩进、冒号和列表写法");
            return;
        }
        // 先用与启动时相同的 LootTable.load() 做完整校验，再写入正式文件。
        // 否则 entries 元素写错等“语法合法但语义非法”的内容会落盘，当前内存表被保留，
        // 下次重启时该表却会加载失败，造成配置丢失。
        File validationFile = null;
        try {
            validationFile = File.createTempFile("web-validate-", ".tmp", plugin.getDataFolder());
            Files.write(validationFile.toPath(), body.getBytes(UTF8));
            LootTable candidate = LootTable.load(validationFile, expectedName);
            validateCandidateReferences(candidate, expectedName);
        } catch (Throwable exception) {
            plugin.getLogger().warning("网页保存的战利品表校验失败: " + expectedName
                    + " - " + exception.getMessage());
            send(exchange, 400, "text/plain; charset=UTF-8",
                    "配置校验失败，请检查 entries、collections、display-name、reset-time 等字段");
            return;
        } finally {
            if (validationFile != null && validationFile.exists() && !validationFile.delete()) {
                validationFile.deleteOnExit();
            }
        }
        // 保存旧原文，任何后续失败都据此回滚正式文件与运行时状态。
        final byte[] oldBytes;
        try {
            oldBytes = file.isFile() ? Files.readAllBytes(file.toPath()) : null;
        } catch (Throwable exception) {
            send(exchange, 500, "text/plain; charset=UTF-8", "保存失败：无法读取旧配置用于回滚");
            return;
        }
        if (!plugin.getLootManager().saveRaw(table, expectedName, body)) {
            send(exchange, 409, "text/plain; charset=UTF-8", "保存失败：表已被重载或文件不可写");
            return;
        }
        // 文件已经原子写入；必须等内存表也重载完成再返回，否则网页紧接着读取会拿到旧内容。
        if (!reloadTablesAndWait()) {
            rollbackSavedTable(expectedName, oldBytes);
            send(exchange, 500, "text/plain; charset=UTF-8", "保存失败：重载失败，已回滚到旧配置");
            return;
        }
        send(exchange, 200, "text/plain; charset=UTF-8", "SAVED");
    }

    /** 全集语义校验：collections 必须指向当前存在的表，自引用允许，但不得形成循环引用。 */
    private void validateCandidateReferences(LootTable candidate, String expectedName) {
        for (String collection : candidate.getCollections()) {
            if (collection == null || collection.trim().isEmpty()) {
                throw new IllegalArgumentException("collections 含空表名");
            }
            if (collection.equalsIgnoreCase(expectedName)) {
                continue;
            }
            if (!plugin.getLootManager().exists(collection)) {
                throw new IllegalArgumentException("collections 引用了不存在的表: " + collection);
            }
        }
        // 构造候选全集（候选表替换旧表）后检查跨表循环；自引用按既有语义放行。
        Map<String, LootTable> graph = new LinkedHashMap<String, LootTable>();
        for (LootTable existing : plugin.getLootManager().getTables()) {
            graph.put(existing.getName().toLowerCase(java.util.Locale.ROOT), existing);
        }
        graph.put(expectedName.toLowerCase(java.util.Locale.ROOT), candidate);
        for (String start : graph.keySet()) {
            if (hasCollectionCycle(start, graph, new java.util.HashSet<String>(),
                    new java.util.HashSet<String>())) {
                throw new IllegalArgumentException("collections 存在循环引用: " + start);
            }
        }
    }

    private static boolean hasCollectionCycle(String name, Map<String, LootTable> graph,
                                              java.util.Set<String> visiting,
                                              java.util.Set<String> visited) {
        String key = name.toLowerCase(java.util.Locale.ROOT);
        if (visited.contains(key)) {
            return false;
        }
        if (!visiting.add(key)) {
            return true;
        }
        LootTable table = graph.get(key);
        if (table != null) {
            for (String reference : table.getCollections()) {
                if (reference == null) {
                    continue;
                }
                String target = reference.trim().toLowerCase(java.util.Locale.ROOT);
                if (target.equals(key)) {
                    continue;
                }
                if (graph.containsKey(target) && hasCollectionCycle(target, graph, visiting, visited)) {
                    return true;
                }
            }
        }
        visiting.remove(key);
        visited.add(key);
        return false;
    }

    /** 重载失败后恢复旧文件，并尽力重新加载旧内容作为运行时状态。 */
    private void rollbackSavedTable(String expectedName, byte[] oldBytes) {
        if (oldBytes == null) {
            return;
        }
        try {
            File target = plugin.getLootManager().fileOf(expectedName);
            FileUtil.saveText(new String(oldBytes, UTF8), target);
            if (!reloadTablesAndWait()) {
                plugin.getLogger().warning("网页保存回滚后的战利品表重载仍未完成: " + expectedName);
            }
        } catch (Throwable exception) {
            plugin.getLogger().warning("网页保存回滚失败: " + expectedName + " - " + exception.getMessage());
        }
    }

    /**
     * 用 SnakeYAML 安全构造器解析 YAML，只做语法检查，不实例化任意类。
     * 1.8.8 的 SnakeYAML 使用无参 SafeConstructor，1.20+ 使用 SafeConstructor(LoaderOptions)，
     * 反射选择可用签名，避免插件在某一代服务端上直接 NoSuchMethodError。
     */
    private static Object parseSafeYaml(String body) throws Exception {
        Class<?> yamlClass = Class.forName("org.yaml.snakeyaml.Yaml");
        Class<?> baseClass = Class.forName("org.yaml.snakeyaml.constructor.BaseConstructor");
        Class<?> safeClass = Class.forName("org.yaml.snakeyaml.constructor.SafeConstructor");
        Object constructor;
        try {
            Class<?> optionsClass = Class.forName("org.yaml.snakeyaml.LoaderOptions");
            Object options = optionsClass.getConstructor().newInstance();
            // SnakeYAML 1.x 没有 alias 上限；2.x 通过 LoaderOptions 暴露。能设就设，
            // 降低恶意 YAML 用 alias 炸弹在网页保存接口上放大内存/CPU 的风险。
            try {
                optionsClass.getMethod("setMaxAliasesForCollections", int.class).invoke(options, 100);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:723", t);
                // 旧版 SnakeYAML 无此选项；请求仍有 2MB 上限与 token/Host 校验。
            }
            try {
                optionsClass.getMethod("setNestingDepthLimit", int.class).invoke(options, 64);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:728", t);
                // 旧版无此选项
            }
            constructor = safeClass.getConstructor(optionsClass).newInstance(options);
        } catch (ClassNotFoundException noOptions) {
            constructor = safeClass.getConstructor().newInstance();
        } catch (NoSuchMethodException noOptionsConstructor) {
            constructor = safeClass.getConstructor().newInstance();
        }
        Object yaml = yamlClass.getConstructor(baseClass).newInstance(constructor);
        return yamlClass.getMethod("load", String.class).invoke(yaml, body);
    }

    private String readBody(HttpExchange exchange, int limit) throws Exception {
        // 先看声明的 Content-Length，超大请求直接拒绝，避免读满 2MB 才报错。
        String declared = exchange.getRequestHeaders().getFirst("Content-Length");
        if (declared != null) {
            try {
                if (Long.parseLong(declared.trim()) > limit) {
                    throw new IllegalArgumentException("内容超过 2MB 限制");
                }
            } catch (NumberFormatException ignored) {
                // 非法 Content-Length 交给后续实际读取限制兜底
            }
        }
        // 按字节限制，而不是按 char 限制：UTF-8 中文最多 3 字节/字，
        // 旧实现允许 2M 个字符，实际可占 6MB 以上内存。
        InputStream input = exchange.getRequestBody();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] chunk = new byte[8192];
        int read;
        while ((read = input.read(chunk)) >= 0) {
            if (buffer.size() + read > limit) {
                throw new IllegalArgumentException("内容超过 2MB 限制");
            }
            buffer.write(chunk, 0, read);
        }
        return new String(buffer.toByteArray(), UTF8);
    }

    private String query(HttpExchange exchange, String key) {
        try {
            String raw = exchange.getRequestURI().getRawQuery();
            if (raw == null) {
                return null;
            }
            for (String part : raw.split("&")) {
                int index = part.indexOf('=');
                if (index <= 0) {
                    continue;
                }
                if (key.equals(URLDecoder.decode(part.substring(0, index), "UTF-8"))) {
                    return URLDecoder.decode(part.substring(index + 1), "UTF-8");
                }
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/web/WebEditorServer.java:783", t);
            // 忽略
        }
        return null;
    }

    private void send(HttpExchange exchange, int code, String contentType, String body) throws Exception {
        byte[] bytes = body.getBytes(UTF8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
        // 页面只使用内联样式/脚本与同源 fetch；禁止外部脚本、表单提交和框架嵌套，
        // 即使未来某处漏转义，也不能把 token 发到第三方域。
        headers.set("Content-Security-Policy",
                "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; "
                        + "connect-src 'self'; img-src 'self' data:; base-uri 'none'; form-action 'none'; "
                        + "frame-ancestors 'none'");
        exchange.sendResponseHeaders(code, bytes.length);
        OutputStream output = exchange.getResponseBody();
        output.write(bytes);
        output.flush();
    }

    /**
     * 在主线程（Folia 为全局区域线程）重载全部战利品表，并等待完成。
     * HTTP 线程只等待、不直接改 LootManager，避免与区域线程并发读写表缓存。
     */
    private boolean reloadTablesAndWait() {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicBoolean ok = new AtomicBoolean(false);
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    plugin.closeEditorViews();
                    plugin.getLootManager().loadAll();
                    ok.set(true);
                } catch (Throwable exception) {
                    plugin.getLogger().warning("网页触发的战利品表重载失败: " + exception.getMessage());
                } finally {
                    done.countDown();
                }
            }
        };
        try {
            Scheduler.run(task);
        } catch (Throwable exception) {
            plugin.getLogger().warning("无法调度网页重载任务: " + exception.getMessage());
            return false;
        }
        try {
            if (!done.await(10L, TimeUnit.SECONDS)) {
                plugin.getLogger().warning("网页重载等待超时，表文件已保存但内存重载可能仍在进行。");
                return false;
            }
        } catch (InterruptedException interrupted) {
            // HTTP 工作线程会被后续请求复用，不能留下中断标记。
            Thread.interrupted();
            plugin.getLogger().warning("网页重载等待被中断，已清理中断标记。");
            return false;
        }
        return ok.get();
    }

}
