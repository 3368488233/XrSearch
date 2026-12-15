package com.xrsearch.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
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
}