package com.xrsearch.web;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 真正启动本机 HttpServer，覆盖 WebEditorServer 的路由、鉴权、限流、读写与错误分支。 */
class WebEditorServerTest {

    private static final String TOKEN = "test-secret-token-1234567890";

    private WebEditorServer server;
    private int port;
    private XrSearchContext plugin;
    private Path dir;

    @BeforeAll
    static void boot() {
        FakeBukkit.install();
    }

    @AfterAll
    static void stop() {
        FakeBukkit.uninstall();
    }

    @BeforeEach
    void setUp(@TempDir Path tempDir) {
        FakeBukkit.scheduler().clear();
        dir = tempDir;
        TestFixtures.writeLootTable(dir, "civilian",
                TestFixtures.simpleTable("civilian", Material.DIAMOND, 120));
        plugin = TestFixtures.createPlugin(dir, snapshot(TOKEN));
        plugin.getLootManager().loadAll();
        server = new WebEditorServer(plugin);
        server.start();
        assertTrue(server.isRunning());
        URI uri = URI.create(server.url());
        port = uri.getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
            server.stop(); // stop 必须可重复调用
        }
    }

    private static SettingsSnapshot snapshot(final String token) {
        return TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override
            public void customize(Settings settings) {
                settings.webEditorEnabled = true;
                settings.webEditorBind = "127.0.0.1";
                settings.webEditorAllowRemote = false;
                settings.webEditorToken = token;
                settings.webEditorPort = 0;
                settings.webEditorPublicUrl = "";
            }
        });
    }

    private Response request(String method, String path, String tokenHeader, String origin, String host, String body)
            throws Exception {
        StringBuilder raw = new StringBuilder();
        raw.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        raw.append("Host: ").append(host == null ? "127.0.0.1:" + port : host).append("\r\n");
        raw.append("Connection: close\r\n");
        if (tokenHeader != null) {
            raw.append("X-Token: ").append(tokenHeader).append("\r\n");
        }
        if (origin != null) {
            raw.append("Origin: ").append(origin).append("\r\n");
        }
        byte[] bodyBytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        if (body != null) {
            raw.append("Content-Type: text/yaml; charset=UTF-8\r\n");
            raw.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        }
        raw.append("\r\n");
        Socket socket = new Socket("127.0.0.1", port);
        try {
            socket.setSoTimeout(15000);
            OutputStream output = socket.getOutputStream();
            output.write(raw.toString().getBytes(StandardCharsets.US_ASCII));
            if (bodyBytes.length > 0) {
                output.write(bodyBytes);
            }
            output.flush();
            InputStream input = socket.getInputStream();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) >= 0) {
                buffer.write(chunk, 0, read);
            }
            String all = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            int split = all.indexOf("\r\n\r\n");
            assertTrue(split > 0, "响应必须包含头部与正文分隔: " + all);
            String[] lines = all.substring(0, split).split("\r\n");
            int status = Integer.parseInt(lines[0].split(" ")[1]);
            Map<String, String> headers = new HashMap<String, String>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(lines[i].substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT),
                            lines[i].substring(colon + 1).trim());
                }
            }
            return new Response(status, headers, all.substring(split + 4));
        } finally {
            socket.close();
        }
    }


    private Response get(String path, String token) throws Exception {
        return request("GET", path, token, null, null, null);
    }

    private Thread runScheduledTasks() {
        final Set<Integer> ran = new HashSet<Integer>();
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                long deadline = System.currentTimeMillis() + 3000L;
                while (System.currentTimeMillis() < deadline) {
                    for (FakeScheduler.Task task : FakeBukkit.scheduler().tasks()) {
                        if (ran.add(task.id)) {
                            task.run();
                        }
                    }
                    try {
                        Thread.sleep(5L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static final class Response {
        final int status;
        final Map<String, String> headers;
        final String body;

        Response(int status, Map<String, String> headers, String body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }
    }

    @Test
    void htmlAndSecurityHeadersAndUnknownPath() throws Exception {
        Response page = get("/", TOKEN);
        assertEquals(200, page.status);
        assertTrue(page.body.contains("<html") || page.body.toLowerCase().contains("<!doctype"), "应返回编辑器页面");
        assertEquals("text/html; charset=UTF-8", page.headers.get("content-type"));
        assertEquals("DENY", page.headers.get("x-frame-options"));
        assertEquals("no-store", page.headers.get("cache-control"));

        Response index = get("/index.html", TOKEN);
        assertEquals(200, index.status);
        Response missing = get("/nope", TOKEN);
        assertEquals(404, missing.status);
        assertTrue(missing.body.contains("Not Found"));
    }

    @Test
    void tokenRequiredForHeaderAndQueryAndAuthErrors() throws Exception {
        assertEquals(403, get("/", null).status);
        assertEquals(403, get("/", "wrong").status);
        assertEquals(403, get("/?token=wrong", null).status);
        // 查询 token 仅用于兼容旧链接，仍可通过校验
        assertEquals(200, get("/?token=" + TOKEN, null).status);
        assertEquals(200, get("/", "  " + TOKEN + "  ").status);
        assertEquals(403, request("GET", "/", repeat('a', 300), null, null, null).status);
    }

    @Test
    void hostAndOriginAreCheckedAfterToken() throws Exception {
        Response badHost = request("GET", "/", TOKEN, null, "evil.example", null);
        assertEquals(403, badHost.status);
        assertEquals("Host/Origin 校验失败", badHost.body);
        Response badOrigin = request("GET", "/", TOKEN, "http://evil.example", null, null);
        assertEquals(403, badOrigin.status);
        Response okOrigin = request("GET", "/", TOKEN, "http://127.0.0.1:" + port, null, null);
        assertEquals(200, okOrigin.status);
        Response httpsOrigin = request("GET", "/", TOKEN, "https://127.0.0.1:" + port, null, null);
        assertEquals(200, httpsOrigin.status);
    }

    @Test
    void repeatedAuthFailuresTriggerTemporaryLock429() throws Exception {
        for (int i = 0; i < 10; i++) {
            Response failed = get("/", "bad");
            assertEquals(403, failed.status, "失败次数应被计数但前 10 次返回 403");
        }
        Response locked = get("/", "bad");
        assertEquals(429, locked.status);
        assertNotNull(locked.headers.get("retry-after"));
        assertTrue(locked.body.contains("稍后再试"));
        // 锁定期内即使带正确 token 也拒绝，避免绕过限流
        assertEquals(429, get("/", TOKEN).status);
    }

    @Test
    void tablesListJsonTextAndMethodGuards() throws Exception {
        Response json = get("/api/tables", TOKEN);
        assertEquals(200, json.status);
        assertEquals("application/json; charset=UTF-8", json.headers.get("content-type"));
        assertTrue(json.body.contains("\"name\":\"civilian\""));
        assertTrue(json.body.contains("\"entries\":1"));
        // 第二次命中 revision 缓存
        assertEquals(json.body, get("/api/tables", TOKEN).body);
        Response text = get("/api/tables?format=text", TOKEN);
        assertEquals(200, text.status);
        assertEquals("civilian\n", text.body);
        Response post = request("POST", "/api/tables", TOKEN, null, null, "");
        assertEquals(405, post.status);
    }

    @Test
    void tableGetPostValidateAndSave() throws Exception {
        assertEquals(400, get("/api/table", TOKEN).status);
        assertEquals(400, get("/api/table?name=", TOKEN).status);
        assertEquals(400, get("/api/table?name=" + repeat('x', 65), TOKEN).status);
        assertEquals(404, get("/api/table?name=missing", TOKEN).status);
        Response get = get("/api/table?name=civilian", TOKEN);
        assertEquals(200, get.status);
        assertTrue(get.body.contains("material: DIAMOND"));

        assertEquals(400, request("POST", "/api/table?name=civilian", TOKEN, null, null, "entries: [").status);
        assertEquals(400, request("POST", "/api/table?name=civilian", TOKEN, null, null, "[]").status);
        assertEquals(400, request("POST", "/api/table?name=civilian", TOKEN, null, null, "{}").status);
        assertEquals(400, request("POST", "/api/table?name=civilian", TOKEN, null, null,
                "name: civilian\nentries: notalist\n").status);
        assertTrue(oversizeBodyRejected("2097153", new byte[0]), "声明的 Content-Length 超限必须直接拒绝");
        assertTrue(oversizeBodyRejected(null, new byte[2 * 1024 * 1024 + 1]),
                "未声明 Content-Length 时按实际字节数拒绝超限");
        assertEquals(405, request("PUT", "/api/table?name=civilian", TOKEN, null, null, "").status);

        String edited = TestFixtures.simpleTable("civilian", Material.EMERALD, 120) + "# edited-by-web\n";
        Thread runner = runScheduledTasks();
        try {
            Response saved = request("POST", "/api/table?name=civilian", TOKEN, null, null, edited);
            assertEquals(200, saved.status);
            assertEquals("SAVED", saved.body);
        } finally {
            runner.interrupt();
        }
        Response after = get("/api/table?name=civilian", TOKEN);
        assertEquals(200, after.status);
        assertTrue(after.body.contains("material: EMERALD"));
        assertTrue(after.body.contains("# edited-by-web"));

        // 文件被手动删除后的 404 分支
        Files.delete(dir.resolve("loot").resolve("civilian.yml"));
        assertEquals(404, get("/api/table?name=civilian", TOKEN).status);
    }

    @Test
    void reloadRouteMethodGuardAndScheduledSuccess() throws Exception {
        assertEquals(405, get("/api/reload", TOKEN).status);
        Thread runner = runScheduledTasks();
        try {
            Response ok = request("POST", "/api/reload", TOKEN, null, null, "");
            assertEquals(200, ok.status);
            assertEquals("OK", ok.body);
        } finally {
            runner.interrupt();
        }
    }

    @Test
    void disabledAndUnsafeRemoteStartBranches() {
        XrSearchContext disabledPlugin = TestFixtures.createPlugin(dir.resolve("disabled"), TestFixtures.snapshot(
                new TestFixtures.SettingsCustomizer() {
                    @Override
                    public void customize(Settings settings) {
                        settings.webEditorEnabled = false;
                    }
                }));
        WebEditorServer disabled = new WebEditorServer(disabledPlugin);
        disabled.start();
        assertFalse(disabled.isRunning());
        assertNull(disabled.url());
        disabled.stop();

        XrSearchContext remotePlugin = TestFixtures.createPlugin(dir.resolve("remote"), TestFixtures.snapshot(
                new TestFixtures.SettingsCustomizer() {
                    @Override
                    public void customize(Settings settings) {
                        settings.webEditorBind = "0.0.0.0";
                        settings.webEditorAllowRemote = true;
                        settings.webEditorToken = "short";
                        settings.webEditorPort = 0;
                    }
                }));
        WebEditorServer remote = new WebEditorServer(remotePlugin);
        remote.start();
        assertFalse(remote.isRunning(), "外网绑定且 token 过短必须拒绝启动");
        remote.stop();
    }


    private boolean oversizeBodyRejected(String declaredLength, final byte[] body) throws Exception {
        java.lang.reflect.Method readBody = WebEditorServer.class.getDeclaredMethod(
                "readBody", com.sun.net.httpserver.HttpExchange.class, int.class);
        readBody.setAccessible(true);
        final com.sun.net.httpserver.Headers headers = new com.sun.net.httpserver.Headers();
        if (declaredLength != null) {
            headers.set("Content-Length", declaredLength);
        }
        com.sun.net.httpserver.HttpExchange exchange = new com.sun.net.httpserver.HttpExchange() {
            @Override public com.sun.net.httpserver.Headers getRequestHeaders() { return headers; }
            @Override public com.sun.net.httpserver.Headers getResponseHeaders() { return new com.sun.net.httpserver.Headers(); }
            @Override public java.net.URI getRequestURI() { return java.net.URI.create("/api/table?name=civilian"); }
            @Override public String getRequestMethod() { return "POST"; }
            @Override public com.sun.net.httpserver.HttpContext getHttpContext() { return null; }
            @Override public void close() { }
            @Override public InputStream getRequestBody() { return new java.io.ByteArrayInputStream(body); }
            @Override public OutputStream getResponseBody() { return new ByteArrayOutputStream(); }
            @Override public void sendResponseHeaders(int rCode, long responseLength) { }
            @Override public java.net.InetSocketAddress getRemoteAddress() { return null; }
            @Override public int getResponseCode() { return 0; }
            @Override public java.net.InetSocketAddress getLocalAddress() { return null; }
            @Override public String getProtocol() { return "HTTP/1.1"; }
            @Override public Object getAttribute(String name) { return null; }
            @Override public void setAttribute(String name, Object value) { }
            @Override public void setStreams(InputStream i, OutputStream o) { }
            @Override public com.sun.net.httpserver.HttpPrincipal getPrincipal() { return null; }
        };
        try {
            readBody.invoke(server, exchange, 2 * 1024 * 1024);
            return false;
        } catch (java.lang.reflect.InvocationTargetException failure) {
            return failure.getCause() instanceof IllegalArgumentException;
        }
    }

    private static String repeat(char c, int count) {
        StringBuilder builder = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            builder.append(c);
        }
        return builder.toString();
    }
}
