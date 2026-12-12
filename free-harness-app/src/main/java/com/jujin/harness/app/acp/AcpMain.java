package com.jujin.harness.app.acp;

import com.jujin.harness.app.AgentApp;
import com.jujin.harness.app.chat.ChatAgent;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * ACP v1 stdio 入口：先保存协议 stdout 并把它重定向到 stderr，再启动容器（不装 HTTP）。
 */
public final class AcpMain {

    private AcpMain() {}

    public static void run(String[] args) throws Exception {
        var protocolOut = System.out;
        System.setOut(System.err);   // 容器/日志一律 stderr，stdout 只出协议
        var writer = new AcpEventWriter(protocolOut);
        var app = AgentApp.start(args, false);
        AcpServer server = new AcpServer(new ChatAgentAcpBridge(app.get(ChatAgent.class)), writer);
        try (var reader = new BufferedReader(new InputStreamReader(System.in,
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                server.handleLine(line);
            }
        } finally {
            server.closeAll();
            app.close();
        }
    }
}
