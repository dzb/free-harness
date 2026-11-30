package com.jujin.harness.market.service;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.HttpClientFacade;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 板块成分股读取（东财 clist）：板块名 → 板块代码 → 成分列表。
 *
 * <p>板块代码表（行业 t:2 + 概念 t:3）内存缓存 10 分钟；成分按板块代码现取（不落库），
 * 限流由 {@link HttpClientFacade} 与调用方节奏控制。所有解析为静态方法，便于单测。
 */
public final class SectorMembersService {

    /** 成分股一行。 */
    public record Member(String code, String name, Double price, Double changePct) {}
    /** 板块（名称 ↔ 代码）。 */
    public record Board(String code, String name, String type) {}

    private static final List<String> HOSTS = List.of(
        "https://push2.eastmoney.com", "https://push2delay.eastmoney.com");
    private static final long BOARD_TTL_MS = 10 * 60 * 1000L;
    private static final int MAX_MEMBERS = 200;

    private final HttpClientFacade http;
    private volatile List<Board> boards = List.of();
    private volatile long boardsAt;

    @com.jujin.freeway.ioc.annotation.Inject
    public SectorMembersService(HttpClientFacade http) { this.http = http; }

    /** 板块成分（最多 limit 条）；板块名不存在 → 空列表。 */
    public List<Member> members(String sector, int limit) throws Exception {
        String code = resolve(sector);
        if (code == null) return List.of();
        var root = get("/api/qt/clist/get?pn=1&pz=" + MAX_MEMBERS
            + "&po=1&np=1&fltt=2&invt=2&fid=f3&fs=b:" + code + "&fields=f12,f14,f2,f3");
        return parseMembers(root, limit);
    }

    /** 板块名 → 板块代码（精确优先，其次包含匹配）；找不到返回 null。 */
    public String resolve(String sector) throws Exception {
        return match(boards(), sector);
    }

    /** 行业+概念板块表（10 分钟内存缓存；行业源不可用时只返回概念）。 */
    List<Board> boards() throws Exception {
        long now = System.currentTimeMillis();
        var cached = boards;
        if (!cached.isEmpty() && now - boardsAt < BOARD_TTL_MS) return cached;
        var list = new ArrayList<Board>();
        list.addAll(parseBoards(get("/api/qt/clist/get?pn=1&pz=200&po=1&np=1&fltt=2&invt=2"
            + "&fid=f3&fs=m:90+t:3&fields=f12,f14"), "concept"));
        try {
            list.addAll(parseBoards(get("/api/qt/clist/get?pn=1&pz=200&po=1&np=1&fltt=2&invt=2"
                + "&fid=f3&fs=m:90+t:2&fields=f12,f14"), "industry"));
        } catch (Exception ignored) {
            // 行业接口本机常被重置；概念板块已足够，不因此整体失败
        }
        if (!list.isEmpty()) {
            boards = List.copyOf(list);
            boardsAt = now;
        }
        return boards;
    }

    private JsonObject get(String path) throws Exception {
        IOException last = null;
        for (String host : HOSTS) {
            try {
                var req = HttpRequest.newBuilder()
                    .uri(java.net.URI.create(host + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", DataUtils.UA)
                    .header("Referer", "https://quote.eastmoney.com/")
                    .header("Accept", "application/json, text/plain, */*")
                    .GET().build();
                var resp = http.send(req,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200) {
                    var root = JsonUtils.parseObject(resp.body());
                    if (root != null) return root;
                }
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("no eastmoney host responded");
    }

    /** 解析板块列表（f12=代码，f14=名称）。 */
    static List<Board> parseBoards(JsonObject root, String type) {
        var arr = diff(root);
        if (arr == null) return List.of();
        var out = new ArrayList<Board>();
        for (int i = 0; i < arr.size(); i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            String code = item.getString("f12");
            String name = item.getString("f14");
            if (code == null || code.isBlank() || name == null || name.isBlank()) continue;
            out.add(new Board(code, name, type));
        }
        return out;
    }

    /** 解析成分股（f12=代码，f14=名称，f2=现价，f3=涨跌幅%）。 */
    static List<Member> parseMembers(JsonObject root, int limit) {
        var arr = diff(root);
        if (arr == null) return List.of();
        var out = new ArrayList<Member>();
        int max = Math.max(1, Math.min(MAX_MEMBERS, limit));
        for (int i = 0; i < arr.size() && out.size() < max; i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            String code = item.getString("f12");
            if (code == null || code.isBlank()) continue;
            out.add(new Member(code, item.getString("f14"),
                item.getDouble("f2"), item.getDouble("f3")));
        }
        return out;
    }

    private static JsonArray diff(JsonObject root) {
        if (root == null) return null;
        var data = root.getObject("data");
        if (data == null) return null;
        var diff = data.get("diff");
        return diff instanceof JsonArray a ? a : null;
    }

    /** 名称匹配：精确（忽略大小写）优先，其次包含；歧义取最短名称。 */
    static String match(List<Board> boards, String sector) {
        if (sector == null || sector.isBlank() || boards == null) return null;
        String q = sector.strip();
        for (var b : boards) if (b.name().equalsIgnoreCase(q)) return b.code();
        String bestCode = null;
        int bestLen = Integer.MAX_VALUE;
        for (var b : boards) {
            if (b.name().contains(q) || q.contains(b.name())) {
                if (b.name().length() < bestLen) { bestLen = b.name().length(); bestCode = b.code(); }
            }
        }
        return bestCode;
    }
}
