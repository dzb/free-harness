package com.jujin.harness.app.acp;

import java.io.PrintStream;
import java.util.Map;

/** stdout 协议流：一行一条 JSON，写完 flush；多线程串行化。 */
final class AcpEventWriter {

    private final PrintStream out;

    AcpEventWriter(PrintStream out) { this.out = out; }

    synchronized void send(Map<String, Object> message) {
        out.println(AcpJsonRpc.write(message));
        out.flush();
    }

    void result(Object id, Object result) {
        send(AcpJsonRpc.response(id, result));
    }

    void error(Object id, int code, String message) {
        send(AcpJsonRpc.error(id, code, message));
    }

    void notify(String method, Map<String, Object> params) {
        send(AcpJsonRpc.notification(method, params));
    }
}
