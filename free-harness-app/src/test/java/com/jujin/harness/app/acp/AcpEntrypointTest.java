package com.jujin.harness.app.acp;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ACP 入口契约：stdout 单行 JSON、入口方法存在。 */
class AcpEntrypointTest {

    @Test
    void protocolStreamCarriesOnlyJsonLines() {
        var out = new ByteArrayOutputStream();
        var server = new AcpServer(new AcpAgentPort() {
            @Override public String newSession(String cwd) { return "chat-1"; }
            @Override public com.jujin.harness.app.chat.ChatAgent.ChatResponse prompt(
                String s, String t, AcpPromptSink sink) {
                return new com.jujin.harness.app.chat.ChatAgent.ChatResponse
                    .TextResponse("ok");
            }
            @Override public void cancel(String s) {}
            @Override public void close(String s) {}
        }, new AcpEventWriter(new PrintStream(out, true, StandardCharsets.UTF_8)));

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"nope\"}");

        var lines = out.toString(StandardCharsets.UTF_8).lines()
            .filter(l -> !l.isBlank()).toList();
        assertEquals(2, lines.size());
        for (String line : lines) {
            var parsed = AcpJsonRpc.parse(line);
            assertEquals("2.0", parsed.getString("jsonrpc"));
        }
        assertTrue(lines.get(1).contains("\"code\":" + AcpProtocol.METHOD_NOT_FOUND));
    }

    @Test
    void acpMainIsCallableEntrypoint() throws Exception {
        Method m = AcpMain.class.getMethod("run", String[].class);
        assertNotNull(m);
        assertEquals(void.class, m.getReturnType());
        assertTrue(java.lang.reflect.Modifier.isPublic(m.getModifiers()));
    }
}
