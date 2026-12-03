package com.jujin.harness.strategy.research;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.indicator.AiguConfig;
import com.jujin.harness.market.indicator.AiguFramework;
import com.jujin.harness.market.indicator.AiguSignal;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.TimingScoreUtil;

import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 信号级研究 — 不跑组合回测，直接统计 Aigu 触发样本的未来收益。
 *
 * <p>这不是策略、不进插件注册表、不影响默认决策。用途是回答“哪类触发真的有 forward edge”，
 * 为后续 policy 消融提供候选，而不是在组合回测里盲调参数。
 *
 * <p>口径：
 * <ul>
 *   <li>K 线 QFQ；每 {@code step} 个交易日抽样一次，避免逐日全量评估过慢。</li>
 *   <li>触发日收盘后决策，次日开盘入场；未来 5/10/20 个交易日收盘计算收益。</li>
 *   <li>breadth = 同一抽样日全样本触发只数（不是策略 top50 的 breadth，方向一致但绝对值不同）。</li>
 *   <li>regime 用基准 200MA/60MA 的简单三态，仅作分层。</li>
 *   <li>样本来自当前 universe，天然有存活者偏差；结论不能替代前瞻验证。</li>
 * </ul>
 */
public final class AiguSignalStudy {

    private static final int WARMUP_BARS = 140;
    private static final int[] HORIZONS = {5, 10, 20};

    private AiguSignalStudy() {}

    public static void main(String[] args) throws Exception {
        var opt = Options.parse(args);
        Files.createDirectories(opt.out.getParent());
        String url = DataLayout.sqliteUrl(DataLayout.marketDb());
        Database db = Database.create(PoolConfig.defaults(url, "sa", ""));
        try {
            var store = new KLineStore(db, new AdjustmentFactorStore(db));
            var bars = store.batchQuery(Market.CN, KLineStore.Period.DAILY,
                opt.from.minusDays(460), opt.to.plusDays(40), KLineStore.ADJUST_QFQ);
            var index = new IndexKLineStore(db);
            var benchmark = index.query(opt.benchmark, opt.from.minusDays(600),
                opt.to.plusDays(40));
            System.out.println("K线: codes=" + bars.stockCount() + " rows=" + bars.totalRows()
                + " benchmark=" + opt.benchmark + " bars=" + benchmark.size());
            run(opt, bars, benchmark);
        } finally {
            db.close();
        }
    }

    private static void run(Options opt, KLineStore.BatchResult bars,
                            List<KLineBar> benchmarkBars) throws IOException {
        if (benchmarkBars.isEmpty()) {
            throw new IllegalStateException("缺少基准 " + opt.benchmark);
        }
        var benchmark = new Benchmark(benchmarkBars);

        var dates = new TreeSet<LocalDate>();
        for (String code : bars.codes()) {
            for (KLineBar b : bars.forCode(code)) {
                if (!b.date().isBefore(opt.from) && !b.date().isAfter(opt.to)) dates.add(b.date());
            }
        }
        var sampleDates = new ArrayList<LocalDate>();
        int i = 0;
        for (LocalDate d : dates) {
            if (i++ % opt.step == 0) sampleDates.add(d);
        }
        System.out.println("抽样日: " + sampleDates.size() + " (" + opt.from + "→" + opt.to
            + ", step=" + opt.step + ")");

        var codes = bars.codes().stream()
            .filter(c -> !isBse(c))
            .filter(c -> bars.forCode(c).size() >= WARMUP_BARS + 25)
            .sorted()
            .limit(opt.maxCodes > 0 ? opt.maxCodes : Long.MAX_VALUE)
            .toList();
        System.out.println("研究 codes=" + codes.size());
        var framework = new AiguFramework(AiguConfig.calibrated());

        // per-code trigger sessions; parallel because AiguFramework is pure and bar lists are read-only.
        var sessions = codes.parallelStream()
            .map(code -> scanCode(code, bars.forCode(code), sampleDates, framework))
            .filter(s -> !s.isEmpty())
            .flatMap(List::stream)
            .toList();
        System.out.println("触发样本: " + sessions.size());

        var breadth = new HashMap<LocalDate, Integer>();
        for (var s : sessions) breadth.merge(s.date, 1, Integer::sum);

        var rows = new ArrayList<Row>();
        for (var s : sessions) {
            var future = forward(s, bars.forCode(s.code), benchmark);
            if (future == null) continue;
            rows.add(new Row(s.date, s.code, s.rule, s.confidence, breadth.get(s.date),
                future.regime, future.timing, future.fwd5, future.fwd10, future.fwd20,
                future.excess5, future.excess10, future.excess20));
        }
        rows.sort(Comparator.comparing((Row r) -> r.date).thenComparing(r -> r.code));

        try (BufferedWriter w = Files.newBufferedWriter(opt.out, StandardCharsets.UTF_8)) {
            w.write("date,code,rule,confidence,breadth,regime,timing,fwd5,fwd10,fwd20,excess5,excess10,excess20\n");
            for (var r : rows) {
                w.write(String.join(",", r.date.toString(), r.code, r.rule,
                    f(r.confidence), Integer.toString(r.breadth), Integer.toString(r.regime),
                    f(r.timing),
                    f(r.fwd5), f(r.fwd10), f(r.fwd20),
                    f(r.excess5), f(r.excess10), f(r.excess20)) + "\n");
            }
        }
        summarize(rows);
        System.out.println("CSV: " + opt.out.toAbsolutePath());
    }

    private static List<Session> scanCode(String code, List<KLineBar> bars,
                                          List<LocalDate> sampleDates, AiguFramework framework) {
        var out = new ArrayList<Session>();
        var idx = new HashMap<LocalDate, Integer>();
        for (int i = 0; i < bars.size(); i++) idx.put(bars.get(i).date(), i);
        for (LocalDate d : sampleDates) {
            Integer i = idx.get(d);
            if (i == null || i < WARMUP_BARS - 1 || i + 1 >= bars.size()) continue;
            var slice = bars.subList(i - WARMUP_BARS + 1, i + 1);
            var a = framework.evaluate(slice);
            if (!a.triggered()) continue;
            var best = a.bestTrigger();
            if (best == null) continue;
            out.add(new Session(d, code, best.rule().name(), a.confidence()));
        }
        return out;
    }

    private static Future forward(Session s, List<KLineBar> bars, Benchmark benchmark) {
        int i = -1;
        for (int k = 0; k < bars.size(); k++) {
            if (bars.get(k).date().equals(s.date)) { i = k; break; }
        }
        if (i < 0 || i + 1 >= bars.size()) return null;
        double entry = bars.get(i + 1).open().doubleValue();
        if (entry <= 0) return null;
        int regime = benchmark.regime(s.date);
        double timing = benchmark.timing(s.date);
        double[] fwd = new double[HORIZONS.length];
        double[] excess = new double[HORIZONS.length];
        for (int h = 0; h < HORIZONS.length; h++) {
            int exit = Math.min(i + 1 + HORIZONS[h], bars.size() - 1);
            if (exit <= i + 1) return null;
            double px = bars.get(exit).close().doubleValue();
            fwd[h] = px / entry - 1;
            excess[h] = fwd[h] - benchmark.forward(s.date, HORIZONS[h]);
        }
        return new Future(regime, timing, fwd[0], fwd[1], fwd[2],
            excess[0], excess[1], excess[2]);
    }

    private static void summarize(List<Row> rows) {
        if (rows.isEmpty()) {
            System.out.println("无样本");
            return;
        }
        System.out.println("\n按规则（fwd20 均值 / 中位数 / 胜率）:");
        var byRule = rows.stream().collect(Collectors.groupingBy(r -> r.rule,
            TreeMap::new, Collectors.toList()));
        System.out.printf("%-28s %6s %9s %9s %8s %9s%n",
            "rule", "n", "mean20", "med20", "win20", "meanEx20");
        for (var e : byRule.entrySet()) {
            var list = e.getValue();
            double mean = list.stream().mapToDouble(r -> r.fwd20).average().orElse(0);
            double med = median(list.stream().mapToDouble(r -> r.fwd20).toArray());
            double win = list.stream().filter(r -> r.fwd20 > 0).count() / (double) list.size();
            double ex = list.stream().mapToDouble(r -> r.excess20).average().orElse(0);
            System.out.printf("%-28s %6d %8.2f%% %8.2f%% %7.1f%% %8.2f%%%n",
                e.getKey(), list.size(), mean * 100, med * 100, win * 100, ex * 100);
        }

        System.out.println("\n按置信度分位（fwd20）:");
        var sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.comparingDouble(r -> r.confidence));
        int n = sorted.size();
        for (int q = 0; q < 5; q++) {
            int from = q * n / 5, to = (q + 1) * n / 5;
            if (from >= to) continue;
            var part = sorted.subList(from, to);
            double mean = part.stream().mapToDouble(r -> r.fwd20).average().orElse(0);
            double win = part.stream().filter(r -> r.fwd20 > 0).count() / (double) part.size();
            System.out.printf("Q%d conf %.0f-%.0f n=%d mean20=%.2f%% win=%.1f%%%n",
                q + 1, part.get(0).confidence, part.get(part.size() - 1).confidence,
                part.size(), mean * 100, win * 100);
        }

        System.out.println("\n按 breadth 分位（fwd20）:");
        var byBreadth = new TreeMap<Integer, List<Row>>();
        for (var r : rows) {
            int bucket = r.breadth <= 5 ? 5 : r.breadth <= 10 ? 10
                : r.breadth <= 20 ? 20 : r.breadth <= 40 ? 40 : 100;
            byBreadth.computeIfAbsent(bucket, k -> new ArrayList<>()).add(r);
        }
        for (var e : byBreadth.entrySet()) {
            var part = e.getValue();
            double mean = part.stream().mapToDouble(r -> r.fwd20).average().orElse(0);
            double win = part.stream().filter(r -> r.fwd20 > 0).count() / (double) part.size();
            System.out.printf("breadth<=%3d n=%5d mean20=%.2f%% win=%.1f%%%n",
                e.getKey(), part.size(), mean * 100, win * 100);
        }

        System.out.println("\n按 timing 分层（fwd20）:");
        for (String rule : List.of("R2_BULL_REVERSAL", "R4_DOUBLE_BOTTOM", "R8_HEALTHY_EXHAUST")) {
            for (boolean low : new boolean[]{true, false}) {
                var part = rows.stream().filter(r -> r.rule.equals(rule))
                    .filter(r -> low ? r.timing < 40 : r.timing >= 40).toList();
                if (part.isEmpty()) continue;
                double mean = part.stream().mapToDouble(r -> r.fwd20).average().orElse(0);
                double win = part.stream().filter(r -> r.fwd20 > 0).count() / (double) part.size();
                System.out.printf("%-28s timing%s n=%5d mean20=%7.2f%% win=%.1f%%%n",
                    rule, low ? "<40 " : ">=40", part.size(), mean * 100, win * 100);
            }
        }

        var capitulation = rows.stream()
            .filter(r -> r.timing < 40 && r.breadth >= 100)
            .filter(r -> r.rule.equals("R2_BULL_REVERSAL") || r.rule.equals("R8_HEALTHY_EXHAUST"))
            .toList();
        if (!capitulation.isEmpty()) {
            double mean = capitulation.stream().mapToDouble(r -> r.fwd20).average().orElse(0);
            double win = capitulation.stream().filter(r -> r.fwd20 > 0).count()
                / (double) capitulation.size();
            System.out.printf("%n投降式反转候选 timing<40 & breadth>=100 & R2/R8: "
                + "n=%d mean20=%.2f%% win=%.1f%%%n", capitulation.size(), mean * 100, win * 100);
        }
    }

    private static String f(double v) { return String.format("%.6f", v); }

    private static double median(double[] a) {
        if (a.length == 0) return 0;
        var b = a.clone();
        java.util.Arrays.sort(b);
        return b.length % 2 == 1 ? b[b.length / 2]
            : (b[b.length / 2 - 1] + b[b.length / 2]) / 2;
    }

    private static boolean isBse(String code) {
        return code.startsWith("92") || code.startsWith("8") || code.startsWith("4");
    }

    private record Session(LocalDate date, String code, String rule, double confidence) {}
    private record Future(int regime, double timing, double fwd5, double fwd10, double fwd20,
                          double excess5, double excess10, double excess20) {}
    private record Row(LocalDate date, String code, String rule, double confidence,
                       int breadth, int regime, double timing, double fwd5, double fwd10, double fwd20,
                       double excess5, double excess10, double excess20) {}

    /** 基准 200MA/60MA 简化三态 + 同窗口 forward。 */
    private static final class Benchmark {
        private final List<KLineBar> bars;
        private final Map<LocalDate, Integer> idx = new HashMap<>();
        Benchmark(List<KLineBar> bars) {
            this.bars = bars;
            for (int i = 0; i < bars.size(); i++) idx.put(bars.get(i).date(), i);
        }
        int regime(LocalDate d) {
            Integer i = idx.get(d);
            if (i == null || i < 200) return 1;
            double px = bars.get(i).close().doubleValue();
            double ma200 = 0, ma60 = 0, ma60prev = 0;
            for (int k = i - 199; k <= i; k++) ma200 += bars.get(k).close().doubleValue();
            for (int k = i - 59; k <= i; k++) ma60 += bars.get(k).close().doubleValue();
            for (int k = i - 64; k <= i - 5; k++) ma60prev += bars.get(k).close().doubleValue();
            ma200 /= 200; ma60 /= 60; ma60prev /= 60;
            if (px > ma200 && ma60 > ma60prev) return 2;
            if (px < ma200 && ma60 < ma60prev) return 0;
            return 1;
        }
        double forward(LocalDate d, int horizon) {
            Integer i = idx.get(d);
            if (i == null || i + 1 + horizon >= bars.size()) return 0;
            double entry = bars.get(i + 1).open().doubleValue();
            double exit = bars.get(i + 1 + horizon).close().doubleValue();
            return entry > 0 ? exit / entry - 1 : 0;
        }
        double timing(LocalDate d) {
            Integer i = idx.get(d);
            if (i == null || i < 60) return 50;
            return TimingScoreUtil.score(bars.subList(0, i + 1));
        }
    }

    private record Options(LocalDate from, LocalDate to, int step, String benchmark,
                           long maxCodes, Path out) {
        static Options parse(String[] args) {
            var m = new HashMap<String, String>();
            for (int i = 0; i < args.length; i++) {
                if (args[i].startsWith("--") && i + 1 < args.length) {
                    m.put(args[i].substring(2), args[++i]);
                }
            }
            return new Options(
                LocalDate.parse(m.getOrDefault("from", "2024-01-01")),
                LocalDate.parse(m.getOrDefault("to", "2025-12-31")),
                Integer.parseInt(m.getOrDefault("step", "5")),
                m.getOrDefault("benchmark", "SH000906"),
                Long.parseLong(m.getOrDefault("max-codes", "0")),
                Path.of(m.getOrDefault("out", "runtime/research/aigu-signals.csv")));
        }
    }
}
