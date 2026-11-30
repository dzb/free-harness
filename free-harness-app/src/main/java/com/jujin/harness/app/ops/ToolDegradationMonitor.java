package com.jujin.harness.app.ops;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.harness.infra.notification.WebhookClient;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.TimeUtils;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 工具降级率巡检 — 每日任务：读最近 24h 日志的 [tool-call] 行，按工具统计降级率，
 * 超阈值（默认 10%，且样本数 ≥20）时 WARN + Webhook 告警。
 *
 * <p>与 {@code scripts/tool_degraded_rate.py} 同口径：legacy 不参与降级率。
 */
public final class ToolDegradationMonitor {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(ToolDegradationMonitor.class);

    private static final DateTimeFormatter TS =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final Pattern TS_RE = Pattern.compile(
        "^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})");
    private static final Pattern CALL_RE = Pattern.compile(
        "\\[tool-call\\] (\\S+) status=(ok|degraded|failed|legacy) elapsed=(\\d+)ms");

    /** 单工具统计。 */
    public record Stat(int ok, int degraded, int failed, int legacy) {
        public int explicitCalls() { return ok + degraded + failed; }
        public double degradedRate() {
            return explicitCalls() == 0 ? 0 : degraded * 100.0 / explicitCalls();
        }
    }

    private final WebhookClient webhook;
    private final double alertPct;
    private final int minCalls;

    @Inject
    public ToolDegradationMonitor(WebhookClient webhook,
                                  @Symbol("${TOOL_DEGRADED_ALERT_PCT:10}") double alertPct,
                                  @Symbol("${TOOL_DEGRADED_ALERT_MIN_CALLS:20}") int minCalls) {
        this.webhook = webhook;
        this.alertPct = alertPct;
        this.minCalls = minCalls;
    }

    /** 每日任务入口：统计 → 告警。返回触发的告警文案（空 = 正常）。 */
    public List<String> checkAndAlert() {
        var since = LocalDateTime.now(TimeUtils.CN_ZONE).minusHours(24);
        var stats = analyze(DataLayout.logsDir(), since);
        var alerts = alerts(stats, minCalls, alertPct);
        for (String a : alerts) LOG.warn("[tool-degraded-alert] {}", a);
        if (!alerts.isEmpty() && webhook != null) {
            webhook.send("【工具降级告警】\n" + String.join("\n", alerts));
        } else if (alerts.isEmpty()) {
            LOG.info("[tool-health] 最近 24h 无超阈值降级（{} 个工具，阈值 {}%，样本 ≥{}）",
                stats.size(), alertPct, minCalls);
        }
        return alerts;
    }

    /** 解析最近窗口内的 [tool-call] 行（.log + .log.gz）。 */
    public static Map<String, Stat> analyze(Path logsDir, LocalDateTime since) {
        var counts = new LinkedHashMap<String, int[]>();   // [ok, degraded, failed, legacy]
        if (logsDir == null || !Files.isDirectory(logsDir)) return Map.of();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(logsDir, "harness-*.log*")) {
            for (Path f : files) {
                String name = f.getFileName().toString();
                try (var in = name.endsWith(".gz")
                    ? new GZIPInputStream(Files.newInputStream(f))
                    : Files.newInputStream(f);
                     var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    reader.lines().forEach(line -> accumulate(line, since, counts));
                } catch (Exception e) {
                    LOG.debug("[tool-health] 跳过日志 {}: {}", f, e.getMessage());
                }
            }
        } catch (Exception e) {
            LOG.warn("[tool-health] 读取日志目录失败: {}", e.getMessage());
            return Map.of();
        }
        var out = new LinkedHashMap<String, Stat>();
        counts.forEach((tool, c) -> out.put(tool, new Stat(c[0], c[1], c[2], c[3])));
        return out;
    }

    private static void accumulate(String line, LocalDateTime since, Map<String, int[]> counts) {
        Matcher ts = TS_RE.matcher(line);
        if (!ts.find()) return;
        LocalDateTime at;
        try { at = LocalDateTime.parse(ts.group(1), TS); } catch (Exception e) { return; }
        if (at.isBefore(since)) return;
        Matcher call = CALL_RE.matcher(line);
        if (!call.find()) return;
        int idx = switch (call.group(2)) {
            case "ok" -> 0;
            case "degraded" -> 1;
            case "failed" -> 2;
            default -> 3;
        };
        counts.computeIfAbsent(call.group(1), k -> new int[4])[idx]++;
    }

    /** 阈值判定（纯函数）：显式样本 ≥ minCalls 且降级率 ≥ pct。 */
    public static List<String> alerts(Map<String, Stat> stats, int minCalls, double pct) {
        var out = new ArrayList<String>();
        stats.forEach((tool, s) -> {
            if (s.explicitCalls() < Math.max(1, minCalls)) return;
            if (s.degradedRate() < pct) return;
            out.add(String.format("%s 降级率 %.1f%%（%d/%d 次，近 24h，阈值 %.0f%%）",
                tool, s.degradedRate(), s.degraded(), s.explicitCalls(), pct));
        });
        out.sort(Comparator.naturalOrder());
        return out;
    }
}
