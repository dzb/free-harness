package com.jujin.harness.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;


/**
 * CLI 共享工具基类 — 所有子命令继承，提供 HTTP/JSON/打印/路径等公共能力。
 */
public abstract class CliSupport {

    protected static String apiBase = resolveApiBase();

    /** Backend discovery: FA_API_URL env → runtime/http.port → localhost:8080 fallback. */
    private static String resolveApiBase() {
        String env = System.getenv("FA_API_URL");
        if (env != null && !env.isBlank()) return env;
        try {
            String port = Files.readString(Path.of(System.getProperty("user.home"),
                ".free-harness", "runtime", "http.port")).trim();
            if (!port.isEmpty()) return "http://localhost:" + port + "/api";
        } catch (Exception ignored) {
            // No port file (backend not started) — fall through to default
        }
        return "http://localhost:8080/api";
    }

    protected static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    protected static final String BOLD = "\033[1m", GREEN = "\033[32m", YELLOW = "\033[33m";
    protected static final String RED = "\033[31m", CYAN = "\033[36m", RESET = "\033[0m";

    /** Decision → terminal color: SELL red, BUY green, anything else yellow. */
    protected static String decisionColor(String dec) {
        if (dec == null) return YELLOW;
        return dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
    }

    // ── Market detection ──────────────────────────────────

    protected static String mkt(String code) {
        if (code.matches("^0\\d{4}$")) return "HK";
        if (code.matches("^[A-Za-z]{1,5}$")) return "US";
        return "CN";
    }
    protected static String qPath(String code) {
        return switch (mkt(code)) { case "US" -> "/us/quote/" + code; case "HK" -> "/hk/quote/" + code; default -> "/quote/" + code; };
    }
    protected static String kPath(String code, int bars) {
        return switch (mkt(code)) {
            case "US" -> "/us/kline/" + code + "?bars=" + bars;
            case "HK" -> "/hk/kline/" + code + "?range=6mo";
            default -> "/quote/" + code + "/kline?bars=" + bars;
        };
    }
    protected static String aPath(String code, String mode) {
        String m = switch (mkt(code)) {
            case "US" -> "/us/analysis/"; case "HK" -> "/hk/analysis/"; default -> "/analysis/";
        };
        return m + code + (mode != null ? "?mode=" + mode : "");
    }
    protected static String indPath(String code, String name, int bars) {
        return switch (mkt(code)) {
            case "US" -> "/us/indicator/" + code + "/" + name + "?bars=" + bars;
            case "HK" -> "/hk/indicator/" + code + "/" + name + "?bars=" + bars;
            default -> "/cn/indicator/" + code + "/" + name + "?bars=" + bars;
        };
    }

    // ── Shared ─────────────────────────────────────────────

    protected static String get(String path) { return get(path, "GET", 180_000); }
    protected static String get(String path, String method) { return get(path, method, 180_000); }
    protected static String get(String path, String method, int timeout) {
        try {
            var req = HttpRequest.newBuilder().uri(URI.create(apiBase + path))
                .timeout(Duration.ofMillis(timeout));
            if ("POST".equals(method)) req = req.POST(HttpRequest.BodyPublishers.noBody());
            else if ("PUT".equals(method)) req = req.PUT(HttpRequest.BodyPublishers.noBody());
            else if ("DELETE".equals(method)) req = req.DELETE();
            else req = req.GET();
            var resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 503) {
                println(YELLOW + "服务不可用: LLM 未配置" + RESET); return null;
            }
            if (resp.statusCode() / 100 != 2) {
                // 旧实现只特判 500 — 400/404 的 error body 会被上层当 JSON 数据解析后静默变 null
                println(RED + "服务错误 HTTP " + resp.statusCode() + ": "
                    + resp.body().substring(0, Math.min(300, resp.body().length())) + RESET);
                return null;
            }
            return resp.body();
        } catch (ConnectException e) {
            println(RED + "无法连接: " + apiBase.replace("/api","") + " — 后端未启动" + RESET);
            return null;
        } catch (Exception e) {
            println(RED + "错误: " + e.getMessage() + RESET);
            return null;
        }
    }

    // ── Helpers ────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    protected static <T> T parse(String json, Class<T> type) {
        try { return JsonUtils.coerce(JsonUtils.parse(json), type); }
        catch (Exception e) { return null; }
    }

    protected static String attr(String json, String key) {
        if (json == null) return "";
        try {
            var val = JsonUtils.parseObject(json).get(key);
            if (val == null) return "";
            if (val instanceof String s) return s;
            if (val instanceof Number || val instanceof Boolean) return String.valueOf(val);
            return val.toString();
        } catch (Exception e) { return ""; }
    }

    protected static String extractStr(String json, String key) { return attr(json, key); }
    protected static String fmt(Double d) { return d != null ? String.format("%.2f", d) : "—"; }
    protected static String pctVal(Double d) { return d != null ? String.format("%+.2f%%", d * 100) : "—"; }
    protected static String pct(String s) {
        if (s == null || s.isBlank()) return "—";
        try { return String.format("%+.2f%%", Double.parseDouble(s) * 100); }
        catch (NumberFormatException e) { return s; }
    }

    protected static List<String> extractArray(String json, String key) {
        var list = new ArrayList<String>();
        if (json == null) return list;
        try {
            if (key != null) {
                var arr = JsonUtils.parseObject(json).getArray(key);
                if (arr != null) for (int i = 0; i < arr.size(); i++) list.add(arr.get(i).toString());
            } else {
                var arr = JsonUtils.parseArray(json);
                for (int i = 0; i < arr.size(); i++) list.add(arr.get(i).toString());
            }
        } catch (Exception e) { /* return empty */ }
        return list;
    }

    protected static Map<String, String> extractFields(String json) {
        var map = new LinkedHashMap<String, String>();
        try {
            var obj = JsonUtils.parseObject(json);
            for (String k : obj.keySet()) {
                var v = obj.get(k);
                if (v instanceof String s) map.put(k, s);
                else if (v instanceof Number) map.put(k, v.toString());
            }
        } catch (Exception e) { /* return empty */ }
        return map;
    }

    protected static String extractArrayStr(String json, String key) {
        if (json == null) return "";
        try {
            var arr = JsonUtils.parseObject(json).getArray(key);
            if (arr == null) return "";
            var sb = new StringBuilder();
            for (int i = 0; i < arr.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append(arr.getString(i));
            }
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    protected static void printWrapped(String s, int width, String indent) {
        if (s == null || s.isBlank()) return;
        for (String line : s.split("\n"))
            println(indent + line.strip());
    }

    protected static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    protected static String fmtCap(String v) {
        if (v.isEmpty()) return "";
        try {
            double n = Double.parseDouble(v);
            if (n > 1e12) return String.format("%.2fT", n / 1e12);
            if (n > 1e9) return String.format("%.1fB", n / 1e9);
            if (n > 1e8) return String.format("%.1f亿", n / 1e8);
            return v;
        } catch (Exception e) { return v; }
    }

    protected static String rawAttr(String json, String key) {
        if (json == null) return "";
        String q = "\"" + key + "\":{";
        int i = json.indexOf(q);
        if (i < 0) return "";
        i += q.length() - 1;
        int depth = 0;
        for (int j = i; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) return json.substring(i, j + 1); }
        }
        return "";
    }

    protected static String between(String s, String open, String close) {
        int i = s.indexOf(open);
        if (i < 0) return "";
        i += open.length();
        int end = close != null ? s.indexOf(close, i) : s.length();
        return end > i ? s.substring(i, end) : "";
    }

    protected static String fmtChg(String c, String o) {
        try {
            double p = (Double.parseDouble(c) - Double.parseDouble(o)) / Double.parseDouble(o) * 100;
            return String.format(" %+.2f%%", p);
        } catch (Exception e) { return ""; }
    }

    protected static String pad(String s, int n) {
        while (s.length() < n) s = " " + s;
        return s;
    }

    protected static void err(String json) {
        println(RED + "错误: " + attr(json, "error") + RESET);
        String help = attr(json, "help");
        if (!help.isBlank()) println(YELLOW + help + RESET);
    }

    protected static void println(String s) { System.out.println(s); }
}
