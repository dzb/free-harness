package com.jujin.harness.market.service;

import com.jujin.harness.market.Board;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Exchange;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockInfo;
import com.jujin.harness.market.TickerResolver;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.Locale;
import net.sourceforge.pinyin4j.PinyinHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 股票目录索引 — 回答"有哪些股票"和"怎么找到它们"。
 *
 * <h3>单一职责</h3>
 * StockInfoIndex 只管股票的存在性、身份和核心分类字段。
 * 行业和概念标签的加载由 {@link StockInfoEnricher} 负责。
 *
 * <h3>数据来源</h3>
 * East Money 批量 API（fields=f12,f14,f15），启动时加载，持久化到 stocks.jsonl。
 * Exchange 和 Board 从代码前缀推导。
 *
 * <h3>与 StockInfoEnricher 的关系</h3>
 * StockInfoIndex 是"目录"，StockInfoEnricher 是"档案"。
 * 两者互不依赖，由 MarketDataFacade 负责组装完整的 StockInfo。
 */
public final class StockInfoIndex {

    private static final Logger LOG = LoggerFactory.getLogger(StockInfoIndex.class);

    private static final String EASTMONEY_URL =
        "https://push2.eastmoney.com/api/qt/clist/get"
        + "?pn=1&pz=6000&po=1&np=1&fltt=2&invt=2"
        + "&fid=f3&fs=m:0+t:6,m:0+t:80,m:0+t:81,m:1+t:2,m:1+t:23"
        + "&fields=f12,f14,f15";

    /** 内存索引 — 全量股票列表。 */
    private final List<CoreEntry> entries = new CopyOnWriteArrayList<>();
    /** code → CoreEntry；逐码时空查询从 O(n) 降为 O(1)。加载完成后构建。 */
    private volatile Map<String, CoreEntry> byCode = Map.of();
    /** code → "fullPinyin|initials"  如 "guizhoumaotai|gzmt"。 */
    private final ConcurrentHashMap<String, String> pinyinCache = new ConcurrentHashMap<>();
    /** 防止 API 失败后反复重试。 */
    private volatile boolean fetchAttempted;

    /** 股票主数据表：生产路径的单一真源（旧 stocks.jsonl 仅在表空时一次性导入）。 */
    public static final String TABLE_MASTER = "stock_master";
    private static final String MASTER_DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE_MASTER + " (\n"
        + "    market      CHAR(2)     NOT NULL,\n"
        + "    code        CHAR(6)     NOT NULL,\n"
        + "    name        TEXT        NOT NULL,\n"
        + "    exchange    VARCHAR(8),\n"
        + "    board       VARCHAR(8),\n"
        + "    area        TEXT,\n"
        + "    updated_at  TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,\n"
        + "    PRIMARY KEY (market, code)\n"
        + ")";

    private final Path cacheFile;
    private final com.jujin.harness.market.http.HttpClientFacade http;
    private final com.jujin.harness.market.store.UniverseHistoryStore history;
    /** null = 无库兼容模式（测试/离线工具，沿用 stocks.jsonl 读写）。 */
    private final Database db;
    private final DuckDbAnalyticsReader analytics;

    /** 测试/无历史快照场景。 */
    public StockInfoIndex(com.jujin.harness.market.http.HttpClientFacade http) {
        this(http, null, null);
    }

    /** 测试/无库兼容场景（沿用 stocks.jsonl）。 */
    public StockInfoIndex(com.jujin.harness.market.http.HttpClientFacade http,
                          com.jujin.harness.market.store.UniverseHistoryStore history) {
        this(http, history, null);
    }

    @Inject
    public StockInfoIndex(com.jujin.harness.market.http.HttpClientFacade http,
                          com.jujin.harness.market.store.UniverseHistoryStore history,
                          Database db) {
        this.cacheFile = com.jujin.harness.kernel.DataLayout.cacheDir().resolve("stocks.jsonl");
        this.http = http;
        this.history = history;
        this.db = db;
        if (db != null) db.execute(MASTER_DDL);
        this.analytics = db != null ? DuckDbAnalyticsReader.fromEnvironment(db) : null;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部条目
    // ═══════════════════════════════════════════════════════════════

    /** 核心字段 — StockInfo 的 Tier-1 数据，目录级别。 */
    record CoreEntry(String code, String name, Market market,
                     Exchange exchange, Board board, String area) {}

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /** 确保索引已加载（幂等）。整体同步 — 旧实现 check-then-act 无锁，
     *  warmup 线程与首个 /api/search 并发时双双拉全量、索引条目翻倍（审计 F-17）。 */
    public synchronized void ensureLoaded() {
        if (!entries.isEmpty()) return;
        if (fetchAttempted) return; // API already failed this session, don't retry
        if (db != null) {
            loadFromDb();
            if (entries.isEmpty()) {
                int imported = importLegacyJsonlToDb();
                if (imported > 0) {
                    LOG.info("stock_master imported {} rows from legacy stocks.jsonl", imported);
                    loadFromDb();
                }
            }
            if (!entries.isEmpty()) {
                warmLoaded();
                LOG.info("StockInfoIndex loaded: {} stocks (stock_master)", entries.size());
                return;
            }
        } else if (Files.exists(cacheFile)) {
            loadStocksJsonl();
            if (!entries.isEmpty()) { // loaded from cache
                rebuildByCode();
                return;
            }
        }
        // Cache miss — fetch from remote
        fetchFromEastMoney();
        if (entries.isEmpty()) fetchFromSina();   // CDN blocked → fallback
        if (!entries.isEmpty()) {
            warmLoaded();
        } else {
            fetchAttempted = true;
            LOG.warn("Stock index is empty — search disabled until next restart");
        }
        LOG.info("StockInfoIndex loaded: {} stocks", entries.size());
    }

    private void warmLoaded() {
        for (var e : entries) {
            TickerResolver.cache(e.name, e.code);
            pinyinCache.put(e.code, toPinyin(e.name));
        }
        rebuildByCode();
    }

    /**
     * 获取核心字段 — 不含行业/概念（由 MarketDataFacade 组装 StockInfoEnricher 数据）。
     */
    public StockInfo getCore(StockIdentity stock) {
        ensureLoaded();
        var e = findEntry(stock.code());
        if (e == null) return null;
        var identity = StockIdentity.of(e.code, e.name, e.market);
        return StockInfo.fromIdentity(identity, e.area);
    }

    /**
     * 获取 StockIdentity 快捷方法 — 不创建 StockInfo，更轻量。
     *
     * @return StockIdentity，未找到返回 null
     */
    public StockIdentity getIdentity(String code) {
        ensureLoaded();
        var e = findEntry(code);
        return e == null ? null : StockIdentity.of(e.code, e.name, e.market);
    }

    private CoreEntry findEntry(String code) {
        if (code == null) return null;
        var map = byCode;
        if (map.isEmpty() && !entries.isEmpty()) {
            rebuildByCode();
            map = byCode;
        }
        return map.get(code);
    }

    private synchronized void rebuildByCode() {
        var map = new HashMap<String, CoreEntry>(entries.size());
        for (var e : entries) map.put(e.code, e);
        byCode = Map.copyOf(map);
    }

    /**
     * 时点身份：历史回测按 {@code universe_history} 快照的成员/名称返回；
     * 实时/准实时评分按当前索引的上市状态返回（新上市自动纳入、退市不复活），
     * 不再用固定 7 天阈值猜测快照是否“够新”。
     *
     * <p>当前索引不可用（启动拉取失败/缓存为空）时才退回历史快照，避免整个宇宙变空。
     * 历史 asOf 永远不使用当前索引，避免未来函数。
     */
    public StockIdentity getIdentity(String code, LocalDate asOf) {
        ensureLoaded();
        if (history != null && asOf != null) {
            var snap = history.latestOnOrBefore(asOf);
            if (snap.isPresent()) {
                if (!useCurrentIndexForLive(asOf, com.jujin.harness.market.TimeUtils.nowCn(),
                        !entries.isEmpty())) {
                    String name = snap.get().nameByCode().get(code);
                    return name == null ? null : StockIdentity.of(code, name, Market.CN);
                }
                // live && current index loaded → 当前索引就是最新上市/退市状态
            }
        }
        return getIdentity(code);
    }

    /** 实时/准实时才用当前索引；历史 asOf 或当前索引为空时保留历史快照。 */
    static boolean useCurrentIndexForLive(LocalDate asOf, LocalDate today, boolean currentIndexLoaded) {
        if (asOf == null || today == null || !currentIndexLoaded) return false;
        return !asOf.isBefore(today);
    }

    /**
     * 搜索股票 — 5 阶段搜索：精确代码 → 前缀 → 子串 → 拼音 → TickerResolver。
     *
     * @param query 搜索关键词
     * @param limit 最大返回数
     * @return 匹配的 StockIdentity 列表
     */
    public List<StockIdentity> search(String query, int limit) {
        ensureLoaded();
        if (query == null || query.isBlank()) return List.of();
        String q = query.trim().toLowerCase(Locale.ROOT);
        var results = new ArrayList<StockIdentity>();

        // Phase 1: 精确代码匹配
        for (var e : entries) {
            if (e.code.equals(q) || e.code.equalsIgnoreCase(query.trim())) {
                results.add(StockIdentity.of(e.code, e.name, e.market));
                if (results.size() >= limit) return results;
            }
        }

        // Phase 2: 名称/代码前缀匹配
        for (var e : entries) {
            if (resultsContains(results, e.code)) continue;
            if (e.code.startsWith(q) || e.name.startsWith(query.trim())) {
                results.add(StockIdentity.of(e.code, e.name, e.market));
                if (results.size() >= limit) return results;
            }
        }

        // Phase 3: 名称子串匹配
        for (var e : entries) {
            if (resultsContains(results, e.code)) continue;
            if (e.name.contains(query.trim()) || e.name.toLowerCase(Locale.ROOT).contains(q)) {
                results.add(StockIdentity.of(e.code, e.name, e.market));
                if (results.size() >= limit) return results;
            }
        }

        // Phase 4: 拼音匹配（全拼 + 首字母）
        for (var e : entries) {
            if (resultsContains(results, e.code)) continue;
            String cached = pinyinCache.get(e.code);
            if (cached == null) continue;
            String[] parts = cached.split("\\|", 2);
            String full = parts.length > 0 ? parts[0] : "";
            String initials = parts.length > 1 ? parts[1] : "";
            if (full.contains(q) || initials.contains(q)) {
                results.add(StockIdentity.of(e.code, e.name, e.market));
                if (results.size() >= limit) return results;
            }
        }

        // Phase 5: TickerResolver 反向搜索
        for (var name : TickerResolver.allNames()) {
            if (results.size() >= limit) return results;
            String code = TickerResolver.resolve(name);
            if (code == null || resultsContains(results, code)) continue;
            String py = toPinyin(name);
            String[] parts = py.split("\\|", 2);
            String full = parts.length > 0 ? parts[0] : "";
            String initials = parts.length > 1 ? parts[1] : "";
            if (full.contains(q) || initials.contains(q)) {
                for (var e : entries) {
                    if (e.code.equals(code)) {
                        results.add(StockIdentity.of(e.code, e.name, e.market));
                        break;
                    }
                }
            }
        }

        return results;
    }

    /** 索引条目数。 */
    public int size() { return entries.size(); }


    /** 获取所有 CN 市场条目的代码列表。 */
    public List<String> allCnCodes() {
        ensureLoaded();
        var result = new ArrayList<String>(entries.size());
        for (var e : entries) {
            if (e.market == Market.CN) result.add(e.code);
        }
        return result;
    }

    /**
     * 时点宇宙指纹（P1-B）：与 allCnCodes(asOf) 同一套选择（历史非 live 用 universe_history
     * 最近快照，live/无快照用当前索引），对排序后的 code|name|st 与来源做 SHA-256 短 hex；
     * 名称/ST/成员/来源变化都会改变指纹。
     */
    public String universeFingerprint(LocalDate asOf) {
        ensureLoaded();
        var sb = new StringBuilder();
        if (history != null && asOf != null) {
            var today = com.jujin.harness.market.TimeUtils.nowCn();
            boolean live = useCurrentIndexForLive(asOf, today, !entries.isEmpty());
            var snap = history.latestOnOrBefore(asOf);
            if (snap.isPresent() && !live) {
                sb.append("history:").append(snap.get().date()).append('\n');
                var names = snap.get().nameByCode();
                var codes = new java.util.ArrayList<>(names.keySet());
                java.util.Collections.sort(codes);
                for (String code : codes) {
                    String name = names.get(code);
                    sb.append(code).append('|').append(name == null ? "" : name).append('|')
                        .append(snap.get().isSt(code) ? "1" : "0").append('\n');
                }
                return shortSha(sb.toString());
            }
        }
        sb.append("current\n");
        var codes = new java.util.ArrayList<String>();
        var byCode = new java.util.HashMap<String, CoreEntry>();
        for (var e : entries) {
            if (e.market == Market.CN) {
                codes.add(e.code);
                byCode.put(e.code, e);
            }
        }
        java.util.Collections.sort(codes);
        for (String code : codes) {
            var e = byCode.get(code);
            sb.append(code).append('|').append(e.name == null ? "" : e.name).append('|')
                .append(UniverseFilter.isStStock(e.name) ? "1" : "0").append('\n');
        }
        return shortSha(sb.toString());
    }

    private static String shortSha(String text) {
        try {
            var d = java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    /**
     * 时点宇宙成员（P1-3）：历史 asOf（非 live）从 universe_history 最近 ≤asOf 快照取成员
     * （包含当时退市/ST 股，避免幸存者偏差）；live 才用当前索引。无任何历史快照覆盖时保留
     * 旧 fallback 到当前索引，但明确记录 WARN（非 PIT，结果 coverage 应为 NONE/非 COVERED）。
     */
    public List<String> allCnCodes(LocalDate asOf) {
        ensureLoaded();
        if (history == null || asOf == null) return allCnCodes();
        var today = com.jujin.harness.market.TimeUtils.nowCn();
        boolean live = useCurrentIndexForLive(asOf, today, !entries.isEmpty());
        var snap = history.latestOnOrBefore(asOf);
        if (snap.isPresent() && !live) {
            return new ArrayList<>(snap.get().codes());
        }
        if (snap.isEmpty() && !live) {
            LOG.warn("universe_history 无 {} 及之前快照 — 回退当前索引（非 PIT，存在幸存者偏差）",
                asOf);
        }
        return allCnCodes();
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 加载
    // ═══════════════════════════════════════════════════════════════

    /** 从 stock_master 全量加载（生产主路径：分析层 Parquet 优先，失败回退 SQLite）。 */
    private void loadFromDb() {
        if (analytics != null) {
            try {
                var rows = analytics.stockMasterAll();
                if (rows != null) {
                    for (var r : rows) {
                        addCoreEntry(r.code(), r.name(), r.market(), r.exchange(),
                            r.board(), r.area());
                    }
                    return;
                }
            } catch (Exception e) {
                LOG.warn("StockInfoIndex analytics stock_master failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        try {
            for (var r : db.query("SELECT code, name, market, exchange, board, area FROM "
                    + TABLE_MASTER).list(Row.class)) {
                addCoreEntry(r.asString("code"), r.asString("name"), r.asString("market"),
                    r.asString("exchange"), r.asString("board"), r.asString("area"));
            }
        } catch (Exception e) {
            LOG.warn("Failed to read stock_master: {}", e.getMessage());
        }
    }

    private void addCoreEntry(String code, String name, String marketStr,
                              String exchangeStr, String boardStr, String area) {
        if (code == null || name == null || marketStr == null) return;
        try {
            Market market = Market.parse(marketStr);
            Exchange exchange = exchangeStr != null
                ? Exchange.valueOf(exchangeStr) : Exchange.detect(code);
            Board board = boardStr != null ? Board.valueOf(boardStr) : Board.detect(code);
            entries.add(new CoreEntry(code, name, market, exchange, board,
                area != null ? area : ""));
        } catch (Exception e) {
            LOG.warn("Failed to parse stock_master entry {}: {}", code, e.getMessage());
        }
    }

    /** 旧 stocks.jsonl → stock_master 一次性导入（表空时）。返回导入行数。 */
    private int importLegacyJsonlToDb() {
        if (!Files.exists(cacheFile)) return 0;
        var parsed = parseStocksJsonl();
        if (parsed.isEmpty()) return 0;
        persistEntries(parsed);
        return parsed.size();
    }

    private List<CoreEntry> parseStocksJsonl() {
        var out = new ArrayList<CoreEntry>();
        try {
            for (String line : Files.readAllLines(cacheFile)) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String code = obj.getString("code");
                    String name = obj.getString("name");
                    String marketStr = obj.getString("market");
                    if (code == null || name == null || marketStr == null) continue;
                    Market market = Market.parse(marketStr);
                    String exchangeStr = obj.getString("exchange");
                    String boardStr = obj.getString("board");
                    String area = obj.getString("area");
                    Exchange exchange = exchangeStr != null
                        ? Exchange.valueOf(exchangeStr) : Exchange.detect(code);
                    Board board = boardStr != null
                        ? Board.valueOf(boardStr) : Board.detect(code);
                    if (area == null) area = "";
                    out.add(new CoreEntry(code, name, market, exchange, board, area));
                } catch (Exception e) {
                    LOG.warn("Failed to parse stock cache entry: {}", e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to read stocks.jsonl, will fetch: {}", e.getMessage());
        }
        return out;
    }

    private void loadStocksJsonl() {
        try {
            var lines = Files.readAllLines(cacheFile);
            for (String line : lines) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String code = obj.getString("code");
                    String name = obj.getString("name");
                    String marketStr = obj.getString("market");
                    if (code == null || name == null || marketStr == null) continue;
                    Market market = Market.parse(marketStr);

                    // 兼容旧格式（无 exchange/board/area）
                    String exchangeStr = obj.getString("exchange");
                    String boardStr = obj.getString("board");
                    String area = obj.getString("area");

                    Exchange exchange = (exchangeStr != null)
                        ? Exchange.valueOf(exchangeStr) : Exchange.detect(code);
                    Board board = (boardStr != null)
                        ? Board.valueOf(boardStr) : Board.detect(code);
                    if (area == null) area = "";

                    entries.add(new CoreEntry(code, name, market, exchange, board, area));
                } catch (Exception e) {
                    LOG.warn("Failed to parse stock cache entry: {}", e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to read stocks.jsonl, will fetch: {}", e.getMessage());
            fetchFromEastMoney();
        }
    }

    /** Sina fallback nodes — sh_a/sz_a cover all (incl. GEM/STAR), hs_a adds BSE. */
    private static final String[] SINA_NODES = {"sh_a", "sz_a", "hs_a"};

    private void fetchFromEastMoney() {
        try {
            int page = 1;
            while (true) {
                String url = EASTMONEY_URL.replace("pn=1", "pn=" + page);
                var req = HttpRequest.newBuilder().uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", DataUtils.UA)
                    .header("Referer", "https://quote.eastmoney.com/")
                    .GET().build();
                var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
                JsonObject root = JsonUtils.parseObject(resp.body());
                if (root == null) break;
                JsonObject data = root.getObject("data");
                if (data == null) break;
                var diff = data.get("diff");
                if (!(diff instanceof JsonArray arr) || arr.isEmpty()) break;

                for (int i = 0; i < arr.size(); i++) {
                    JsonObject item = arr.getObject(i);
                    if (item == null) continue;
                    String code = item.getString("f12");
                    String name = item.getString("f14");
                    String area = item.getString("f15");
                    if (code == null || name == null || code.isBlank() || name.isBlank()) continue;
                    Market market = Market.detect(code);
                    if (area == null) area = "";
                    entries.add(new CoreEntry(code, name, market,
                        Exchange.detect(code), Board.detect(code), area));
                }

                Integer total = data.getInt("total");
                if (total != null && entries.size() >= total) break;
                page++;
            }

            persist();

        } catch (Exception e) {
            LOG.warn("Failed to fetch stock list from East Money: {}", e.getMessage());
        }
    }

    /** Sina 兜底 — 当 East Money push2 被 CDN 屏蔽时使用。 */
    private void fetchFromSina() {
        LOG.info("Falling back to Sina for stock list...");
        var seen = new java.util.HashSet<String>();
        int total = 0;
        for (String node : SINA_NODES) {
            int page = 1;
            while (true) {
                try {
                    String url = "https://vip.stock.finance.sina.com.cn/quotes_service"
                        + "/api/json_v2.php/Market_Center.getHQNodeData"
                        + "?page=" + page + "&num=100&sort=symbol&asc=1"
                        + "&node=" + node + "&symbol=&_s_r_a=init";
                    var req = HttpRequest.newBuilder().uri(URI.create(url))
                        .timeout(Duration.ofSeconds(15))
                        .header("User-Agent", DataUtils.UA)
                        .header("Referer", "https://finance.sina.com.cn/")
                        .GET().build();
                    var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() != 200) break;
                    var root = com.jujin.freeway.commons.json.JsonUtils.parseArray(resp.body());
                    if (root == null || root.isEmpty()) break;
                    int added = 0;
                    for (int i = 0; i < root.size(); i++) {
                        var item = root.getObject(i);
                        if (item == null) continue;
                        String code = item.getString("code");
                        String name = item.getString("name");
                        if (code == null || name == null || code.isBlank() || name.isBlank()) continue;
                        if (!seen.add(code)) continue; // dedup across nodes
                        Market market = Market.detect(code);
                        entries.add(new CoreEntry(code, name, market,
                            Exchange.detect(code), Board.detect(code), ""));
                        added++;
                    }
                    total += added;
                    if (added < 100) break; // last page
                    page++;
                } catch (Exception e) {
                    LOG.warn("Sina fetch failed for node={} page={}: {}", node, page, e.getMessage());
                    break;
                }
            }
        }
        if (total > 0) {
            LOG.info("Sina fallback loaded {} stocks", total);
            persist();
        } else {
            LOG.warn("Sina fallback returned no stocks");
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 持久化
    // ═══════════════════════════════════════════════════════════════

    private void persist() {
        if (db != null) {
            persistEntries(entries);
            return;
        }
        try {
            var sb = new StringBuilder();
            for (var e : entries) {
                sb.append("{\"code\":\"").append(e.code)
                  .append("\",\"name\":\"").append(DataUtils.escapeJson(e.name))
                  .append("\",\"market\":\"").append(e.market.name())
                  .append("\",\"exchange\":\"").append(e.exchange.name())
                  .append("\",\"board\":\"").append(e.board.name())
                  .append("\",\"area\":\"").append(DataUtils.escapeJson(e.area))
                  .append("\"}\n");
            }
            Files.createDirectories(cacheFile.getParent());
            Files.writeString(cacheFile, sb.toString());
        } catch (IOException e) {
            LOG.warn("Failed to persist stocks.jsonl: {}", e.getMessage());
        }
    }

    /** stock_master 全量快照写入（事务内删旧插新，保持“整表替换”语义）。 */
    private void persistEntries(List<CoreEntry> items) {
        if (db == null) return;
        com.jujin.harness.market.store.db.DbWriteGate.LOCK.lock();
        try {
            String now = Instant.now().toString();
            var rows = new ArrayList<Object[]>(items.size());
            for (var e : items) {
                rows.add(new Object[]{e.market != null ? e.market.name() : Market.CN.name(),
                    e.code, e.name, e.exchange != null ? e.exchange.name() : null,
                    e.board != null ? e.board.name() : null,
                    e.area != null ? e.area : "", now});
            }
            db.transaction(() -> {
                db.execute("DELETE FROM " + TABLE_MASTER);
                if (!rows.isEmpty()) {
                    db.batch("INSERT OR REPLACE INTO " + TABLE_MASTER
                        + " (market, code, name, exchange, board, area, updated_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)")
                        .rowsRaw(rows.toArray(new Object[0][])).execute();
                }
            });
        } catch (Exception e) {
            LOG.warn("Failed to persist stock_master ({} rows): {}", items.size(), e.getMessage());
        } finally {
            com.jujin.harness.market.store.db.DbWriteGate.LOCK.unlock();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 工具
    // ═══════════════════════════════════════════════════════════════

    private static boolean resultsContains(List<StockIdentity> results, String code) {
        for (var r : results)
            if (r.code().equals(code)) return true;
        return false;
    }

    private static String toPinyin(String chinese) {
        if (chinese == null || chinese.isBlank()) return "";
        String cn = chineseChars(chinese);
        var full = new StringBuilder();
        var initials = new StringBuilder();
        for (char c : cn.toCharArray()) {
            String[] pinyins = PinyinHelper.toHanyuPinyinStringArray(c);
            if (pinyins != null && pinyins.length > 0) {
                String raw = pinyins[0];
                String syllable = raw.length() > 1 ? raw.substring(0, raw.length() - 1) : raw;
                full.append(syllable);
                if (!syllable.isEmpty()) initials.append(syllable.charAt(0));
            }
        }
        return full.toString().toLowerCase(Locale.ROOT) + "|"
            + initials.toString().toLowerCase(Locale.ROOT);
    }

    private static String chineseChars(String name) {
        if (name == null) return "";
        var sb = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (c >= 0x4E00 && c <= 0x9FFF) sb.append(c);
        }
        return sb.toString();
    }
}
