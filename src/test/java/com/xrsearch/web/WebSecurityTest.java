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
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Host / Origin 纯函数；不启动 HTTP 服务端。 */
class WebSecurityTest {

    @Test
    void loopbackHostOnlyAcceptsLoopback() {
        assertTrue(WebEditorServer.hostAllowed("127.0.0.1:8765", "127.0.0.1"));
        assertTrue(WebEditorServer.hostAllowed("localhost:8765", "127.0.0.1"));
        assertTrue(WebEditorServer.hostAllowed("[::1]:8765", "127.0.0.1"));
        assertFalse(WebEditorServer.hostAllowed("evil.example:8765", "127.0.0.1"));
        assertFalse(WebEditorServer.hostAllowed(null, "127.0.0.1"));
        assertFalse(WebEditorServer.hostAllowed("", "127.0.0.1"));
    }

    @Test
    void remoteBindAcceptsProxyHost() {
        assertTrue(WebEditorServer.hostAllowed("mc.example.com", "0.0.0.0"));
    }

    @Test
    void originMustMatchHostExactly() {
        assertTrue(WebEditorServer.originAllowed("http://127.0.0.1:8765", "127.0.0.1:8765"));
        assertTrue(WebEditorServer.originAllowed("https://mc.example.com", "mc.example.com"));
        assertFalse(WebEditorServer.originAllowed("http://evil.example", "127.0.0.1:8765"));
        assertFalse(WebEditorServer.originAllowed("http://127.0.0.1:8765.evil.example", "127.0.0.1:8765"));
        assertTrue(WebEditorServer.originAllowed(null, "127.0.0.1:8765"));
        assertFalse(WebEditorServer.originAllowed("http://127.0.0.1:8765", null));
    }

    @Test
    void headerTokenTakesPriorityOverQueryToken() {
        assertEquals("header-token", WebEditorServer.suppliedToken("header-token", "query-token"));
        assertEquals("query-token", WebEditorServer.suppliedToken(null, "query-token"));
        assertEquals("query-token", WebEditorServer.suppliedToken("   ", "query-token"));
        assertEquals("header-token", WebEditorServer.suppliedToken(" header-token ", null));
        assertNull(WebEditorServer.suppliedToken(null, null));
    }

    @Test
    void reloadEndpointReturns429AfterSixRequestsPerMinute(@TempDir Path dir) throws Exception {
        final String token = "reload-throttle-token-1234567890";
        FakeBukkit.install();
        WebEditorServer server = null;
        Thread pump = null;
        try {
            FakeBukkit.scheduler().clear();
            TestFixtures.writeLootTable(dir, "civilian",
                    TestFixtures.simpleTable("civilian", Material.DIAMOND, 120));
            SettingsSnapshot snapshot = TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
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
            XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot);
            plugin.getLootManager().loadAll();
            server = new WebEditorServer(plugin);
            server.start();
            assertTrue(server.isRunning());
            int port = URI.create(server.url()).getPort();

            // 网页重载要等主线程任务；测试用后台泵驱动 FakeScheduler。
            final Set<Integer> ran = new HashSet<Integer>();
            pump = new Thread(new Runnable() {
                @Override
                public void run() {
                    long deadline = System.currentTimeMillis() + 5000L;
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
            }, "xrs-reload-pump");
            pump.setDaemon(true);
            pump.start();

            for (int i = 1; i <= 10; i++) {
                URL url = new URL("http://127.0.0.1:" + port + "/api/reload");
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("POST");
                connection.setRequestProperty("X-Token", token);
                connection.setConnectTimeout(3000);
                connection.setReadTimeout(3000);
                connection.setDoOutput(true);
                connection.getOutputStream().close();
                int status = connection.getResponseCode();
                String retryAfter = connection.getHeaderField("Retry-After");
                InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                if (stream != null) {
                    stream.close();
                }
                connection.disconnect();
                if (i <= 6) {
                    assertEquals(200, status, "前 6 次重载应正常执行，第 " + i + " 次");
                } else {
                    assertEquals(429, status, "第 " + i + " 次应触发限流 429");
                    assertTrue(retryAfter != null && Integer.parseInt(retryAfter) >= 1,
                            "429 响应必须带 Retry-After");
                }
            }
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
    void reloadThrottleWindowResetsAfterOneMinute() {
        ReloadThrottle throttle = new ReloadThrottle(2, 60_000L, 8);
        long now = 5_000_000L;
        assertEquals(0L, throttle.tryAcquire("127.0.0.1", now));
        assertEquals(0L, throttle.tryAcquire("127.0.0.1", now + 10));
        long retry = throttle.tryAcquire("127.0.0.1", now + 20);
        assertTrue(retry > 0L);
        assertEquals(0L, throttle.tryAcquire("127.0.0.1", now + 60_000L));
    }

    @Test
    void throttleLocksAfterRepeatedFailuresAndResetsOnSuccess() {
        TokenAuthThrottle throttle = new TokenAuthThrottle(3, 60_000L, 300_000L, 16);
        long now = 1_000_000L;
        assertFalse(throttle.retryAfterMillis("1.2.3.4", now) > 0);
        throttle.recordFailure("1.2.3.4", now);
        throttle.recordFailure("1.2.3.4", now + 10);
        assertEquals(2, throttle.failureCount("1.2.3.4", now + 10));
        // 其它地址互不影响
        assertFalse(throttle.retryAfterMillis("5.6.7.8", now + 10) > 0);
        throttle.recordFailure("1.2.3.4", now + 20);
        assertTrue(throttle.retryAfterMillis("1.2.3.4", now + 20) > 0);
        assertEquals(300_000L, throttle.retryAfterMillis("1.2.3.4", now + 20));
        // 锁定期满自动解除，并可重新累计
        assertFalse(throttle.retryAfterMillis("1.2.3.4", now + 300_020) > 0);
        throttle.recordSuccess("1.2.3.4");
        throttle.recordFailure("1.2.3.4", now + 300_030);
        assertFalse(throttle.retryAfterMillis("1.2.3.4", now + 300_030) > 0);

        throttle.recordSuccess("1.2.3.4");
        for (int i = 0; i < 2; i++) {
            throttle.recordFailure("1.2.3.4", now + 400_000 + i);
        }
        throttle.recordSuccess("1.2.3.4");
        assertEquals(0, throttle.failureCount("1.2.3.4", now + 400_000));
    }

    @Test
    void throttleEvictsExpiredAndBoundsTrackedKeys() {
        TokenAuthThrottle throttle = new TokenAuthThrottle(2, 1000L, 5000L, 2);
        throttle.recordFailure("a", 0L);
        throttle.recordFailure("b", 0L);
        // 新失败到来时先清理过期记录，a/b 被移除后只保留 c
        throttle.recordFailure("c", 2000L);
        assertEquals(1, throttle.trackedSize());
        // 窗口过期后旧失败不再累计
        throttle.recordFailure("d", 2000L);
        assertEquals(2, throttle.trackedSize());
        assertFalse(throttle.retryAfterMillis("d", 2000L) > 0);
        assertEquals(0, throttle.failureCount("a", 2000L));
        assertFalse(throttle.retryAfterMillis("a", 2000L) > 0);
    }
}
