package com.jujin.harness.tools;

import com.jujin.harness.analyst.dag.KEY;
import com.jujin.harness.data.client.BaiduKLineClient;
import com.jujin.harness.data.client.TencentKLineClient;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.indicator.TechnicalSummary;
import com.jujin.harness.data.KLineBar;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;


/**
 * 一次性运维工具：CN 日线全量重采为腾讯前复权（qfq）口径。
 *
 * <p>背景：存量日线为不复权（NONE）口径，除权日存在隔夜跳空（实测 5,830 行 >15%）。
 * 本工具将全部 CN 股票日线重采为 qfq（adjust='QFQ'），成交额从存量合并保留
 * （腾讯 qfq 无 amount），并删除窗口（2019-12-01）前旧 NONE 行保证口径一致。
 *
 * <p>并发模型：网络拉取 8 线程并行，DB 写入经单一共享连接串行化
 * （多连接并发写 H2 会锁竞争导致 57014 超时）。
 *
 * <p>用法：{@code mvn -pl free-harness-app exec:java -Dexec.mainClass=com.jujin.harness.tools.ReindexQfqRunner}
 * 参数：{@code --codes 600519,000001}（限定）| {@code --threads N} | {@code --limit N}（抽查）|
 * {@code --derive}（仅重派生周/月线，daily 重采后单独执行）。
 */
public final class ReindexQfqRunner {

    private static final String DB_URL =
        "jdbc:h2:file:" + System.getProperty("user.home")
        + "/.free-harness/store/h2/fundamentals;AUTO_SERVER=TRUE";

    private static final LocalDate SINCE = LocalDate.of(2019, 12, 1);

    private ReindexQfqRunner() {}

    public static void main(String[] args) throws Exception {
        boolean deriveOnly = hasFlag(args, "--derive");
        List<String> codes = parseCodes(args);
        // 批量重采默认 4 线程 — 腾讯 qfq 限流器全局兜底 ≤2 req/s，线程数只是并行取数
        int threads = parseThreads(args, 4);
        Integer limit = parseLimit(args);

        if (codes == null) codes = loadAllCnCodes();
        if (limit != null && codes.size() > limit) codes = new ArrayList<>(codes.subList(0, limit));
        System.out.println((deriveOnly ? "派生模式" : "重采模式") + ": " + codes.size() + " 只, 线程 " + threads);

        if (!deriveOnly) waitForSource();

        var writer = new SharedWriter();
        var failed = ConcurrentHashMap.<String>newKeySet();
        var ok = new AtomicInteger();
        long start = System.nanoTime();
        if (!deriveOnly) writer.optimizeForBulkLoad(); // DROP 二级索引，加速 MERGE
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            // 分批 + 冷却 + 批次前探活：腾讯风控阈值 ~每解封窗口 1000 请求，
            // 风控期批次全部失败只会浪费请求 — 每批前等待源可用（派生模式无需网络，跳过）。
            final int BATCH = 250;
            for (int i = 0; i < codes.size(); i += BATCH) {
                if (!deriveOnly) waitForSource();
                var chunk = codes.subList(i, Math.min(i + BATCH, codes.size()));
                runBatch(executor, chunk, deriveOnly, writer, failed, ok);
                if (!deriveOnly && i + BATCH < codes.size()) {
                    System.out.println("批次完成 " + Math.min(i + BATCH, codes.size())
                        + "/" + codes.size() + ", 冷却 120s...");
                    Thread.sleep(120_000);
                }
            }
            // 失败重试轮（风控窗口后自愈）：最多 3 轮，每轮前探活
            for (int round = 1; round <= 3 && !failed.isEmpty(); round++) {
                System.out.println("== 失败重试轮 " + round + ": " + failed.size() + " 只 ==");
                waitForSource();
                var retry = new ArrayList<>(failed);
                failed.clear();
                runBatch(executor, retry, deriveOnly, writer, failed, ok);
            }
        } finally {
            executor.shutdown();
            executor.awaitTermination(1, TimeUnit.HOURS);
            if (!deriveOnly) writer.restoreIndexes(); // 重建二级索引
            writer.close();
        }
        long secs = (System.nanoTime() - start) / 1_000_000_000L;
        System.out.println("== " + (deriveOnly ? "派生" : "重采") + "完成: 成功 " + ok.get()
            + ", 失败 " + failed.size() + ", 耗时 " + secs + "s ==");
        if (!failed.isEmpty()) System.out.println("失败代码: " + failed);
        System.exit(failed.isEmpty() ? 0 : 1);
    }

    /** 数据源探活 — 腾讯风控时最多等 3 轮（约 3 分钟），仍不可用则放行进入
     *  备用源回退模式（reindexOne 内对每只代码回退 Baidu raw/NONE），不死等。 */
    private static void waitForSource() throws Exception {
        var probe = new TencentKLineClient();
        int attempts = 0;
        System.out.println("数据源探活中...");
        while (true) {
            try {
                var bars = probe.fetchQfq("600519", LocalDate.now().minusDays(10), LocalDate.now());
                if (bars != null && !bars.isEmpty()) {
                    System.out.println("数据源可用，开始重采");
                    return;
                }
            } catch (Exception ignored) {
                // 继续等待
            }
            attempts++;
            if (attempts >= 3) {
                System.out.println("腾讯 qfq 连续不可用（风控/封禁）— 进入备用源回退模式（Baidu raw/NONE）");
                return;
            }
            System.out.println("数据源不可用（风控），60s 后重试...");
            Thread.sleep(60_000);
        }
    }

    private static void runBatch(ExecutorService executor, List<String> codes, boolean deriveOnly,
                                 SharedWriter writer, Set<String> failed, AtomicInteger ok)
            throws Exception {
        var futures = new ArrayList<Future<?>>(codes.size());
        for (String code : codes) {
            futures.add(executor.submit(() -> {
                try {
                    if (deriveOnly) deriveOne(writer, code);
                    else reindexOne(new TencentKLineClient(), writer, code);
                    int n = ok.incrementAndGet();
                    if (n % 200 == 0)
                        System.out.println("进度: " + n + " 完成, 失败 " + failed.size());
                } catch (Exception e) {
                    failed.add(code);
                    System.err.println("失败 " + code + ": " + e.getMessage());
                }
            }));
        }
        for (Future<?> f : futures) f.get();
    }

    /** 重采单只：qfq 日线（锁外网络）+ 写库（共享连接串行）。
     *  腾讯 qfq 不可用（风控/无数据）时回退 Baidu raw（NONE），保证该代码口径自洽。 */
    private static void reindexOne(TencentKLineClient client, SharedWriter writer, String code)
            throws Exception {
        List<KLineBar> daily = null;
        if (!TencentKLineClient.isBlocked()) {
            daily = client.fetchQfq(code, SINCE, LocalDate.now());
        }
        if (daily == null || daily.isEmpty()) {
            var baidu = new BaiduKLineClient().fetch(code);
            if (baidu == null || baidu.isEmpty())
                throw new IllegalStateException("qfq 无数据，且 Baidu 备用源也无数据");
            writer.mergeDailyRaw(code, baidu);
            System.out.println("  回退 Baidu(raw/NONE): " + code + " " + baidu.size() + " 根");
            return;
        }
        writer.rewriteDaily(code, daily);
    }

    /** 派生单只：从日线重算周/月线，口径跟随该股日线基准。 */
    private static void deriveOne(SharedWriter writer, String code) throws Exception {
        List<KLineBar> daily = writer.queryDaily(code, SINCE, LocalDate.now());
        if (daily == null || daily.size() < 20) return;
        String adjust = writer.dailyBasis(code);
        var w = TechnicalSummary.computeWeekly(daily);
        if (w != null && !w.bars().isEmpty())
            writer.mergePeriod(code, "kline_weekly", w.bars(), adjust);
        var m = TechnicalSummary.computeMonthly(daily);
        if (m != null && !m.bars().isEmpty())
            writer.mergePeriod(code, "kline_monthly", m.bars(), adjust);
    }

    /** 单连接池 — 每线程独立连接（写锁竞争靠 LOCK_TIMEOUT 缓解），DDL 走专用连接。 */
    private static final class SharedWriter {

        private final ThreadLocal<Connection> threadConn = ThreadLocal.withInitial(SharedWriter::openNew);

        private static Connection openNew() {
            try {
                Connection c = DriverManager.getConnection(DB_URL, "sa", "");
                c.setAutoCommit(false);
                try (var st = c.createStatement()) {
                    st.execute("SET LOCK_TIMEOUT 60000"); // 60s，避免多连接锁竞争超时
                }
                return c;
            } catch (Exception e) {
                throw new RuntimeException("H2 连接失败", e);
            }
        }

        /** 重采前：DROP 二级索引，MERGE 只维护主键，显著提速。 */
        void optimizeForBulkLoad() {
            try (Connection c = DriverManager.getConnection(DB_URL, "sa", "");
                 var st = c.createStatement()) {
                for (String t : new String[] {"kline_daily", "kline_weekly", "kline_monthly"}) {
                    st.execute("DROP INDEX IF EXISTS idx_" + t + "_code");
                    st.execute("DROP INDEX IF EXISTS idx_" + t + "_date");
                }
                System.out.println("已 DROP 二级索引（重采完成后自动重建）");
            } catch (Exception e) {
                System.err.println("DROP 索引失败（继续）: " + e.getMessage());
            }
        }

        /** 重采后：重建二级索引。 */
        void restoreIndexes() {
            try (Connection c = DriverManager.getConnection(DB_URL, "sa", "");
                 var st = c.createStatement()) {
                for (String t : new String[] {"kline_daily", "kline_weekly", "kline_monthly"}) {
                    st.execute("CREATE INDEX idx_" + t + "_code ON " + t + "(code)");
                    st.execute("CREATE INDEX idx_" + t + "_date ON " + t + "(trade_date)");
                }
                System.out.println("二级索引已重建");
            } catch (Exception e) {
                System.err.println("重建索引失败: " + e.getMessage());
            }
        }

        private Connection conn() {
            return threadConn.get();
        }

        void rewriteDaily(String code, List<KLineBar> daily) throws Exception {
            var conn = conn();
            var amounts = queryAmounts(code);
            try (var ps = conn.prepareStatement("""
                MERGE INTO kline_daily (market, code, trade_date, open, high, low, close, volume, amount, adjust)
                KEY (market, code, trade_date)
                VALUES ('CN', ?, ?, ?, ?, ?, ?, ?, ?, 'QFQ')""")) {
                for (var b : daily) {
                    bindBar(ps, code, b, amounts.getOrDefault(b.date(), BigDecimal.ZERO));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (var ps = conn.prepareStatement(
                    "DELETE FROM kline_daily WHERE market='CN' AND code=? AND trade_date < ?")) {
                ps.setString(1, code);
                ps.setDate(2, Date.valueOf(SINCE));
                ps.executeUpdate();
            }
            conn.commit();
        }

        void mergePeriod(String code, String table, List<? extends KLineBar> bars, String adjust) throws Exception {
            var conn = conn();
            try (var ps = conn.prepareStatement("""
                MERGE INTO %s (market, code, trade_date, open, high, low, close, volume, amount, adjust)
                KEY (market, code, trade_date)
                VALUES ('CN', ?, ?, ?, ?, ?, ?, ?, ?, ?)""".formatted(table))) {
                for (var b : bars) {
                    bindBar(ps, code, b, BigDecimal.ZERO);
                    ps.setString(9, adjust);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            conn.commit();
        }

        /** 备用源回退：腾讯 qfq 不可用时以 Baidu raw 数据 MERGE（NONE），保留存量 amount。 */
        void mergeDailyRaw(String code, List<? extends KLineBar> bars) throws Exception {
            var conn = conn();
            try (var ps = conn.prepareStatement("""
                MERGE INTO kline_daily (market, code, trade_date, open, high, low, close, volume, amount, adjust)
                KEY (market, code, trade_date)
                VALUES ('CN', ?, ?, ?, ?, ?, ?, ?, ?, 'NONE')""")) {
                for (var b : bars) {
                    bindBar(ps, code, b, b.amount());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            conn.commit();
        }

        /** 该股日线口径（QFQ/NONE）— 派生周/月线时跟随，避免混标。 */
        String dailyBasis(String code) throws Exception {
            var conn = conn();
            try (var ps = conn.prepareStatement(
                    "SELECT adjust FROM kline_daily WHERE market='CN' AND code=? LIMIT 1")) {
                ps.setString(1, code);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getString(1);
                }
            }
            return "NONE";
        }

        List<KLineBar> queryDaily(String code, LocalDate from, LocalDate to) throws Exception {
            var conn = conn();
            var bars = new ArrayList<KLineBar>();
            try (var ps = conn.prepareStatement("""
                SELECT trade_date, open, high, low, close, volume
                FROM kline_daily WHERE market='CN' AND code=? AND trade_date BETWEEN ? AND ?
                ORDER BY trade_date""")) {
                ps.setString(1, code);
                ps.setDate(2, Date.valueOf(from));
                ps.setDate(3, Date.valueOf(to));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        var d = rs.getDate(1).toLocalDate();
                        bars.add(new KlineStore.Bar(d,
                            rs.getBigDecimal(2), rs.getBigDecimal(3), rs.getBigDecimal(4),
                            rs.getBigDecimal(5), rs.getLong(6), BigDecimal.ZERO));
                    }
                }
            }
            return bars;
        }

        private Map<LocalDate, BigDecimal> queryAmounts(String code) throws Exception {
            var map = new HashMap<LocalDate, BigDecimal>();
            try (var ps = conn().prepareStatement(
                    "SELECT trade_date, amount FROM kline_daily WHERE market='CN' AND code=?")) {
                ps.setString(1, code);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        var d = rs.getDate(1);
                        var a = rs.getBigDecimal(2);
                        if (d != null && a != null) map.put(d.toLocalDate(), a);
                    }
                }
            }
            return map;
        }

        void close() {
            var c = threadConn.get();
            try { if (c != null) c.close(); } catch (Exception ignored) {}
            threadConn.remove();
        }
    }

    private static void bindBar(PreparedStatement ps, String code, KLineBar b, BigDecimal amount)
            throws Exception {
        ps.setString(1, code);
        ps.setDate(2, Date.valueOf(b.date()));
        ps.setBigDecimal(3, b.open());
        ps.setBigDecimal(4, b.high());
        ps.setBigDecimal(5, b.low());
        ps.setBigDecimal(6, b.close());
        ps.setLong(7, b.volume());
        ps.setBigDecimal(8, amount);
    }

    private static List<String> loadAllCnCodes() throws Exception {
        var codes = new ArrayList<String>();
        try (Connection conn = DriverManager.getConnection(DB_URL, "sa", "");
             var st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT DISTINCT code FROM kline_daily WHERE market='CN' ORDER BY code")) {
            while (rs.next()) codes.add(rs.getString(1));
        }
        return codes;
    }

    private static List<String> parseCodes(String[] args) {
        for (int i = 0; i < args.length - 1; i++) {
            if ("--codes".equals(args[i])) return List.of(args[i + 1].split(","));
        }
        return null;
    }

    private static int parseThreads(String[] args, int dft) {
        for (int i = 0; i < args.length - 1; i++) {
            if ("--threads".equals(args[i])) return Integer.parseInt(args[i + 1]);
        }
        return dft;
    }
    private static Integer parseLimit(String[] args) {
        for (int i = 0; i < args.length - 1; i++) {
            if ("--limit".equals(args[i])) return Integer.parseInt(args[i + 1]);
        }
        return null;
    }

    private static boolean hasFlag(String[] args, String flag) {
        for (String a : args) if (flag.equals(a)) return true;
        return false;
    }
}
