package com.jujin.harness.app;

import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import com.jujin.harness.app.ops.AdminAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** AgentApp 非 loopback 启动判定使用 AdminAuth.configured()（含裸 env/-D/config.json 完整级联）。 */
class AgentAppBindAuthTest {

    @AfterEach
    void clear() {
        System.clearProperty(AdminAuth.TOKEN_KEY);
    }

    private static SymbolSource emptySymbols() {
        return new SymbolSource() {
            @Override public String resolve(String name) { return null; }
            @Override public <T> T resolve(SymbolSpec<T> spec) { return null; }
            @Override public String expand(String input) { return input; }
        };
    }

    @Test
    void rawSyspropTokenEmptySymbolsAllowsNonLoopbackStart() {
        System.setProperty(AdminAuth.TOKEN_KEY, "secret-token");
        var auth = new AdminAuth(emptySymbols());
        assertTrue(auth.configured(), "裸 HARNESS_ADMIN_TOKEN 必须识别");
        assertNull(AgentApp.bindFailureFor("0.0.0.0", auth),
            "非 loopback + 已配置 token 应允许启动");
        assertNull(AdminAuth.bindAuthFailure("0.0.0.0", auth.configured() ? "configured" : null));
    }

    @Test
    void missingTokenStillFailsFastOnNonLoopback() {
        System.clearProperty(AdminAuth.TOKEN_KEY);
        var auth = new AdminAuth(emptySymbols());
        assertFalse(auth.configured());
        String failure = AgentApp.bindFailureFor("0.0.0.0", auth);
        assertNotNull(failure, "非 loopback 无 token 必须 fail-fast");
        assertTrue(failure.contains(AdminAuth.TOKEN_KEY));
        assertNull(AgentApp.bindFailureFor("127.0.0.1", auth), "loopback 不要求 token");
    }
}
