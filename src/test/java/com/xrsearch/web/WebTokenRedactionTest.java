package com.xrsearch.web;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.TestFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** P1-08：Web 编辑器 token 不得出现在公开 URL、脱敏 URL 或脱敏日志中。 */
class WebTokenRedactionTest {

    @Test
    void fingerprintIsStableAndDoesNotRevealToken() {
        String secret = "xrs-secret-token-abcdef123456";
        String fp = WebEditorServer.tokenFingerprint(secret);
        assertTrue(fp.matches("[0-9a-f]{12}"), "指纹应为 12 位十六进制: " + fp);
        assertEquals(fp, WebEditorServer.tokenFingerprint(secret));
        assertNotEquals(fp, WebEditorServer.tokenFingerprint(secret + "x"));
        assertFalse(fp.contains(secret));
        assertEquals("none", WebEditorServer.tokenFingerprint(""));
    }

    @Test
    void redactMasksRawEncodedHeaderAndQueryForms() throws Exception {
        String secret = "abc+/= secret&token";
        String encoded = java.net.URLEncoder.encode(secret, "UTF-8");
        String message = "url=http://127.0.0.1:1/?token=" + encoded
                + " raw=" + secret + " header X-Token: " + secret + " Authorization=Bearer " + secret;
        String cleaned = WebEditorServer.redact(message, secret);
        assertFalse(cleaned.contains(secret), "不得残留明文 token");
        assertFalse(cleaned.contains(encoded), "不得残留 URL 编码 token");
        assertTrue(cleaned.contains("[REDACTED]"));
        String queryOnly = WebEditorServer.redact("GET /?token=other-secret-value&a=1", null);
        assertFalse(queryOnly.contains("other-secret-value"));
        assertTrue(queryOnly.contains("token=[REDACTED]"));
    }

    @Test
    void runningServerNeverLeaksTokenThroughPublicAccessors(@TempDir Path dir) throws Exception {
        final String token = "web-secret-token-0123456789";
        FakeBukkit.install();
        WebEditorServer server = null;
        try {
            TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", org.bukkit.Material.DIAMOND, 10));
            SettingsSnapshot snapshot = TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
                @Override public void customize(Settings settings) {
                    settings.webEditorEnabled = true;
                    settings.webEditorBind = "127.0.0.1";
                    settings.webEditorAllowRemote = false;
                    settings.webEditorToken = token;
                    settings.webEditorPort = 0;
                    settings.webEditorPublicUrl = "";
                }
            });
            XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot);
            plugin.getLootManager().loadAll();
            server = new WebEditorServer(plugin);
            server.start();
            assertTrue(server.isRunning());
            String base = server.url();
            assertNotNull(base);
            assertFalse(base.contains(token), "url() 不得包含 token");
            assertFalse(URI.create(base).getQuery() != null && URI.create(base).getQuery().contains(token));
            String redacted = server.redactedUrl();
            assertNotNull(redacted);
            assertFalse(redacted.contains(token), "redactedUrl() 不得包含 token");
            assertTrue(redacted.contains(WebEditorServer.tokenFingerprint(token)));
            String auth = server.authenticatedUrl();
            assertNotNull(auth);
            assertTrue(auth.contains("token=" + java.net.URLEncoder.encode(token, "UTF-8")),
                    "authenticatedUrl() 仅供私聊命令使用，应带编码后的 token");
            // 公开地址可真正被未认证请求访问并返回 401 而不是含 token 的页面
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                    new java.net.URL(base + "api/reload").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.getOutputStream().close();
            int status = conn.getResponseCode();
            assertTrue(status == 401 || status == 403, "未认证请求必须被拒绝，实际 " + status);
            java.io.InputStream error = conn.getErrorStream();
            if (error != null) {
                java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[1024];
                int n;
                while ((n = error.read(chunk)) > 0) {
                    buffer.write(chunk, 0, n);
                }
                error.close();
                String body = new String(buffer.toByteArray(), "UTF-8");
                assertFalse(body.contains(token), "拒绝响应不得回显 token");
            }
            conn.disconnect();
        } finally {
            if (server != null) {
                server.stop();
            }
            FakeBukkit.uninstall();
        }
    }
}
