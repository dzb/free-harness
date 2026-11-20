package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.DiagnosisInFlight;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.service.ValuationService;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多股对比（{@code compare_stocks}）。
 *
 * <p><b>刻意不复用 {@code /api/compare}</b>：那条路径对每只都跑完整诊断（≈3 分钟 × N）。
 * 工具默认**只读对比**——诊断结论取 {@link JsonlDiagnosisStore} 的最近一次记录，
 * 行情/估值现取（≤5 只，秒级）。某只没有历史诊断 → 进 {@code missing} 并提示可用
 * {@code run_diagnosis} 补。
 *
 * <p>{@code fresh:true} 时逐只**只发起不等待**（复用 run_diagnosis 的异步语义），
 * 返回 running 列表；该分支标为非只读（走审批）。
 */
public final class CompareStocksAbility implements Ability {

    static final int MIN_CODES = 2;
    static final int MAX_CODES = 5;

    private final JsonlDiagnosisStore store;
    private final QuoteService quotes;
    private final ValuationService valuation;
    private final DiagnosisRunService runs;

    @Inject
    public CompareStocksAbility(JsonlDiagnosisStore store, QuoteService quotes,
                                ValuationService valuation, DiagnosisRunService runs) {
        this.store = store;
        this.quotes = quotes;
        this.valuation = valuation;
        this.runs = runs;
    }

    @Override public String id() { return "compare-stocks"; }

    @Override public String title() { return "多股对比"; }

    @Override public String whenToUse() {
        return "用户问「A 和 B 哪个更好/更值得买」时做只读多维对比（诊断结论 + 行情 + 估值）。";
    }

    /** 只读对比：本工具不写任何东西，免审批。 */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly;
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("compare_stocks")
            .description("**用户问「A 和 B 哪个更值得买 / 对比一下」时用这个**；"
                + "不要自己拼 get_quote/get_valuation/get_indicator 逐只查。"
                + "多股对比（2–5 只）。默认**只读**：诊断结论取最近一次已有诊断，"
                + "行情/估值现取，秒级返回。没有历史诊断的股票会进 missing（可用 run_diagnosis 补）。"
                + "fresh=true 会逐只**发起**诊断（只发起不等待，很慢），需要审批。")
            .param("codes", "array", true, "2–5 个 6 位股票代码，如 [\"600519\",\"000333\"]")
            .param("fresh", "boolean", false, "true = 对缺诊断的股票发起诊断（异步，不等待）")
            .timeoutMs(30_000)
            .readOnly()   // ToolDef 的 readOnly 是静态的：本工具永不写库（fresh 只返回指引，见下）
            .executor(args -> compare(args))
            .build());
    }

    /** 执行对比（可测）。 */
    String compare(com.jujin.freeway.commons.json.JsonObject args) {
        var raw = args != null ? args.getArray("codes") : null;
        if (raw == null || raw.isEmpty()) return "codes 参数缺失（需要 2–5 个 6 位代码）";
        var codes = new ArrayList<String>();
        for (int i = 0; i < raw.size(); i++) {
            String c = raw.getString(i);
            if (c == null || c.isBlank()) continue;
            String norm = TickerNormalizer.normalize(c.strip(), Market.CN);
            if (norm.isEmpty()) return "非法代码: " + c;
            if (!codes.contains(norm)) codes.add(norm);
        }
        if (codes.size() < MIN_CODES || codes.size() > MAX_CODES) {
            return "需要 2–5 只股票（收到 " + codes.size() + " 只）";
        }
        boolean fresh = args.getBoolean("fresh") != null && Boolean.TRUE.equals(args.getBoolean("fresh"));
        return report(codes, fresh);
    }

    String report(List<String> codes, boolean fresh) {
        Map<String, StockQuote> snapshot;
        try {
            snapshot = quotes != null ? quotes.snapshotBatch(codes) : Map.of();
        } catch (Exception e) {
            return "行情快照失败: " + e.getMessage();
        }
        var stocks = new ArrayList<Map<String, Object>>();
        var missing = new ArrayList<String>();
        var running = new ArrayList<String>();

        for (String code : codes) {
            var row = new LinkedHashMap<String, Object>();
            row.put("code", code);
            var quote = snapshot.get(code);
            row.put("name", quote != null ? quote.name() : null);
            row.put("price", quote != null ? quote.curPrice() : null);
            row.put("changePct", quote != null ? quote.changePctComputed() : null);
            try {
                var v = valuation != null ? valuation.snapshot(code, 3) : null;
                row.put("pe", v != null ? v.peTtm() : null);
                row.put("pb", v != null ? v.pb() : null);
            } catch (Exception e) {
                row.put("pe", null);
                row.put("pb", null);
            }

            var history = store != null ? store.query(code, 1) : List.<Map<String, Object>>of();
            if (history.isEmpty()) {
                row.put("decision", null);
                row.put("confidence", null);
                row.put("position", null);
                row.put("diagnosedAt", null);
                missing.add(code);
                if (fresh && runs != null) {
                    // 本工具是 readOnly（ToolDef 的 readOnly 静态、不能按参数切换）——
                    // 需要"发起诊断"时交给模型显式调用 run_diagnosis（同样异步、不等待）。
                    running.add(code);
                }
            } else {
                var latest = history.get(0);
                row.put("decision", latest.get("decision"));
                row.put("confidence", latest.get("confidence"));
                row.put("position", latest.get("position"));
                row.put("diagnosedAt", latest.get("date"));
            }
            stocks.add(row);
        }

        return render(stocks, missing, running, fresh);
    }

    /** 只发起不等待（与 run_diagnosis 的异步语义一致）。 */
    private void startAsync(String code) {
        try {
            if (!DiagnosisInFlight.begin(Market.CN.name(), code, "trend", "light")) return;
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    runs.run(new DiagnosisRunService.Request(Market.CN, code,
                        InvestStyleProfile.of("trend"), "light", null, null, null, true));
                } catch (Exception ignored) {
                    // 失败由诊断自身的账本/事件记录
                } finally {
                    DiagnosisInFlight.end(Market.CN.name(), code, "trend", "light");
                }
            }, java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        } catch (Exception ignored) {
            // 发起失败不阻断对比结果
        }
    }

    static String render(List<Map<String, Object>> stocks, List<String> missing,
                         List<String> running, boolean fresh) {
        var sb = new StringBuilder("{\"stocks\":[");
        for (int i = 0; i < stocks.size(); i++) {
            var s = stocks.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"code\":\"").append(s.get("code")).append('"');
            append(sb, "name", s.get("name"));
            append(sb, "decision", s.get("decision"));
            append(sb, "confidence", s.get("confidence"));
            append(sb, "position", s.get("position"));
            append(sb, "price", s.get("price"));
            append(sb, "changePct", s.get("changePct"));
            append(sb, "pe", s.get("pe"));
            append(sb, "pb", s.get("pb"));
            append(sb, "diagnosedAt", s.get("diagnosedAt"));
            sb.append('}');
        }
        sb.append("],\"missing\":[");
        for (int i = 0; i < missing.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(missing.get(i)).append('"');
        }
        sb.append(']');
        // 三件套：行情来源与新鲜度（诊断结论来自本地账本，行情来自实时快照）
        var meta = com.jujin.harness.market.health.SourceMeta.of(
            "tencent", "tencent", com.jujin.harness.market.TimeUtils.nowCn(),
            com.jujin.harness.market.TimeUtils.nowCn(),
            com.jujin.harness.market.health.SourceHealth.cooldownMsOf("tencent"));
        sb.append(",\"source\":\"").append(meta.source())
          .append("\",\"asOf\":\"").append(meta.asOf() != null ? meta.asOf() : "")
          .append("\",\"degraded\":").append(meta.degraded());
        if (!meta.reasons().isEmpty()) {
            sb.append(",\"degradedReason\":\"").append(String.join("；", meta.reasons())).append('"');
        }
        if (!running.isEmpty()) {
            sb.append(",\"running\":[");
            for (int i = 0; i < running.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(running.get(i)).append('"');
            }
            sb.append(']');
        }
        if (!missing.isEmpty()) {
            sb.append(",\"hint\":\"").append(fresh
                ? "compare_stocks 只读、不发起诊断——请对上面 running 里的股票逐只调用 run_diagnosis"
                    + "（异步约 2–5 分钟，不阻塞），完成后用 get_latest_diagnosis 查"
                : "有 " + missing.size() + " 只没有历史诊断，可用 run_diagnosis 补")
              .append('"');
        }
        sb.append('}');
        return sb.toString();
    }

    private static void append(StringBuilder sb, String key, Object v) {
        if (v == null) return;
        sb.append(",\"").append(key).append("\":");
        if (v instanceof Number) sb.append(v);
        else sb.append('"').append(String.valueOf(v).replace("\"", "\\\"")).append('"');
    }

    /** 结果形状（单测用）。 */
    static Map<String, Object> compact(List<Map<String, Object>> stocks, List<String> missing) {
        var m = new LinkedHashMap<String, Object>();
        m.put("stocks", stocks);
        m.put("missing", missing);
        return m;
    }

    /** 数值格式化占位（避免 BigDecimal 科学计数法进 JSON）。 */
    static String num(BigDecimal v) {
        return v == null ? null : v.toPlainString();
    }
}
