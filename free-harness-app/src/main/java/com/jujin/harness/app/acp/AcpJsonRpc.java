package com.jujin.harness.app.acp;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.util.LinkedHashMap;
import java.util.Map;

/** JSON-RPC 2.0 newline-delimited 编解码。 */
final class AcpJsonRpc {

    private AcpJsonRpc() {}

    static Map<String, Object> response(Object id, Object result) {
        var m = new LinkedHashMap<String, Object>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    static Map<String, Object> error(Object id, int code, String message) {
        var m = new LinkedHashMap<String, Object>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        var e = new LinkedHashMap<String, Object>();
        e.put("code", code);
        e.put("message", message);
        m.put("error", e);
        return m;
    }

    static Map<String, Object> notification(String method, Map<String, Object> params) {
        var m = new LinkedHashMap<String, Object>();
        m.put("jsonrpc", "2.0");
        m.put("method", method);
        m.put("params", params);
        return m;
    }

    static JsonObject parse(String line) {
        return JsonUtils.parseObject(line);
    }

    static String write(Object value) {
        return JsonUtils.toJson(value);
    }
}
