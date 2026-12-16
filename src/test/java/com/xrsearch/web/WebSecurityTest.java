package com.xrsearch.web;

import org.junit.jupiter.api.Test;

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
