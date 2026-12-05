package com.jujin.harness.market.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 假设验证账本 — 把 PM 决策的"失效条件"从一段文本变成可追踪的验证单
 * （诊股 agent 化路线 B 阶段 3：结论接验证闭环）。
 *
 * <p>PM 每次出决策都产出 {@code invalidation}（何种可观测情况出现则本判断失效）。
 * 此前它只是报告里的一行字，没人回看。本类把它落成表 + 自动拆出**可机器判定**的部分：
 * <ul>
 *   <li>价格阈值（"跌破 1338 元"/"站稳 1480"）→ 自动建 {@code AlertService} 预警，
 *       到价即触发检查</li>
 *   <li>其余语义条件（"批价跌破前低"/"连续两季营收降超5%"）→ 存为待人工/agent 复核项</li>
 * </ul>
 *
 * <p>这是"实验闭环"的第一环：决策 → 失效条件 → 可观测信号。下一环（回测对照）
 * 由 backtest ability 承担。
 */
public final class InvalidationLedger {

    private final Database db;

    /** 验证单。verdict: pending | invalidated（结论失效）| held（时间窗内未失效，判断得到支持）| closed。 */
    public record Ticket(long id, String code, String name, String investStyle, String decision,
                         int confidence, String invalidation, String conditionType,
                         BigDecimal priceLevel, String direction, String createdAt,
                         String dueDate, String verdict, String note) {}

    /**
     * 直接构造（测试/迁移用）。注意：不可标注 @Inject 供容器解析——主 Database 是
     * market.db，而验证账本必须落 experiments.db（DataModule provider 显式装配）。
     */
    public InvalidationLedger(Database db) {
        this.db = db;
        ensureTable();
    }

    private void ensureTable() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS invalidation_tickets (
              id             INTEGER PRIMARY KEY AUTOINCREMENT,
              code           TEXT NOT NULL,
              name           TEXT NOT NULL,
              invest_style   TEXT NOT NULL,
              decision       TEXT NOT NULL,
              confidence     INTEGER NOT NULL,
              invalidation   TEXT NOT NULL,
              condition_type TEXT NOT NULL,
              price_level    TEXT,
              direction      TEXT,
              created_at     TEXT NOT NULL,
              due_date       TEXT NOT NULL,
              verdict        TEXT NOT NULL DEFAULT 'pending',
              note           TEXT
            )""");
        db.execute("CREATE INDEX IF NOT EXISTS idx_inv_code ON invalidation_tickets(code)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_inv_verdict ON invalidation_tickets(verdict)");
    }

    /**
     * 建单（每次诊断一条；结论为 HOLD 且无失效条件时不建——没有可验证的断言）。
     *
     * @param horizonDays 复核窗口（默认 20 交易日 ≈ 一个月）
     * @return 建好的验证单；或 empty（invalidation 空白 = 不可证伪，不入账）
     */
    public Optional<Ticket> record(String code, String name, String investStyle, String decision,
                                   int confidence, String invalidation, int horizonDays) {
        if (invalidation == null || invalidation.isBlank()) return Optional.empty();
        var parsed = parsePriceCondition(invalidation);
        String now = Instant.now().toString();
        String due = com.jujin.harness.market.TimeUtils.nowCn().plusDays(Math.max(1, horizonDays)).toString();
        var res = db.execute("""
            INSERT INTO invalidation_tickets(code, name, invest_style, decision, confidence,
                invalidation, condition_type, price_level, direction, created_at, due_date, verdict)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,'pending')""",
            code, name != null ? name : "", investStyle != null ? investStyle : "value",
            decision != null ? decision : "HOLD", confidence,
            invalidation.strip(),
            parsed != null ? "price" : "semantic",
            parsed != null ? parsed.level().toPlainString() : null,
            parsed != null ? parsed.direction() : null,
            now, due);
        if (!res.hasGeneratedKey()) return Optional.empty();
        return findById(res.longKey());
    }

    /**
     * 从失效条件文本里抽价格阈值 —— 返回 null 表示无可机器判定部分。
     *
     * <p>支持的形态（中文研报常见写法）：
     * "跌破 1338 元" / "跌破1338" / "站上 1480 元" / "站稳1480" / "突破 1550" / "低于 1200"
     * 方向：below（跌破/低于/失守/下破）→ 触发即失效；above（站上/站稳/突破/升破）→ 反向。
     */
    static PriceCondition parsePriceCondition(String text) {
        if (text == null || text.isBlank()) return null;
        Pattern p = Pattern.compile(
            "(跌破|低于|下破|失守|站上|站稳|突破|升破|高于)\\s*"
                + "([0-9]+(?:\\.[0-9]+)?)\\s*(?:元|块|人民币)?");
        Matcher m = p.matcher(text);

        // 多个价格条件时选"最该盯"的那个：清仓/止损类（跌破）优先于上行确认类（站上），
        // 因为失效单的核心用途是"何时该认错离场"——实测 PM 会同时给
        // "跌破1160清仓"、"批价连续两周<1800"、"站稳1480持有" 多个阈值。
        PriceCondition firstBelow = null;
        PriceCondition firstAbove = null;
        while (m.find()) {
            String verb = m.group(1);
            BigDecimal level;
            try {
                level = new BigDecimal(m.group(2));
            } catch (NumberFormatException e) {
                continue;
            }
            if (level.signum() <= 0) continue;
            // 百分数/财务指标不是股价；"连续两日"也不是单日穿越，交给语义复核。
            String tail = text.substring(m.end()).stripLeading();
            if (tail.startsWith("%") || tail.startsWith("％")) continue;
            int clauseStart = lastClauseBreak(text, m.start());
            String clause = text.substring(clauseStart, Math.min(text.length(), m.end() + 8));
            if (clause.contains("连续") || clause.contains("盘中")
                || FINANCIAL_METRIC.matcher(text.substring(clauseStart, m.start())).find()) {
                continue;
            }
            boolean below = switch (verb) {
                case "跌破", "低于", "下破", "失守" -> true;
                case "站上", "站稳", "突破", "升破", "高于" -> false;
                default -> true;
            };
            var cond = new PriceCondition(below ? "below" : "above", level);
            if (below) {
                // 同向下行阈值取最高（最先触发、最保守的离场线）
                if (firstBelow == null || level.compareTo(firstBelow.level()) > 0) firstBelow = cond;
            } else if (firstAbove == null || level.compareTo(firstAbove.level()) < 0) {
                firstAbove = cond;
            }
        }
        return firstBelow != null ? firstBelow : firstAbove;
    }

    private static final java.util.regex.Pattern FINANCIAL_METRIC =
        java.util.regex.Pattern.compile(
            "毛利率|净利率|营收|收入|净利|利润|ROE|EPS|PE|PB|负债率|现金流|股息率|收益率"
                + "|增长率|同比|环比|评分|仓位|占比|比例|市占率");

    /** 当前分句起点 — 同一句里“毛利率…，股价跌破…”不能因为前半句而误伤后半句。 */
    private static int lastClauseBreak(String text, int before) {
        for (int i = before - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == '，' || c == ',' || c == '；' || c == ';' || c == '。') return i + 1;
        }
        return Math.max(0, before - 20);
    }

    record PriceCondition(String direction, BigDecimal level) {}

    // ── 查询 / 结案 ─────────────────────────────────────────

    public Optional<Ticket> findById(long id) {
        var rows = db.query("SELECT * FROM invalidation_tickets WHERE id = ?", id).list(Row.class);
        return rows.isEmpty() ? Optional.empty() : Optional.of(map(rows.get(0)));
    }

    /** 待复核单（默认全部 pending，新→旧）。 */
    public List<Ticket> pending(int limit) {
        return db.query("SELECT * FROM invalidation_tickets WHERE verdict = 'pending' "
                + "ORDER BY created_at DESC LIMIT ?", limit)
            .list(Row.class).stream().map(InvalidationLedger::map).toList();
    }

    /** 某股的全部验证单（新→旧）——回答"上次诊断的失效条件后来应验了吗"。 */
    public List<Ticket> byCode(String code, int limit) {
        return db.query("SELECT * FROM invalidation_tickets WHERE code = ? "
                + "ORDER BY created_at DESC LIMIT ?", code, limit)
            .list(Row.class).stream().map(InvalidationLedger::map).toList();
    }

    /** 结案：invalidated（失效=判断错了）/ held（窗口内未失效=得到支持）/ closed（作废）。 */
    public boolean settle(long id, String verdict, String note) {
        if (!List.of("invalidated", "held", "closed").contains(verdict))
            throw new IllegalArgumentException("verdict 必须是 invalidated|held|closed: " + verdict);
        return db.execute("UPDATE invalidation_tickets SET verdict = ?, note = ? "
            + "WHERE id = ? AND verdict = 'pending'", verdict, note, id).rows() > 0;
    }

    private static Ticket map(Row r) {
        String level = r.asString("price_level");
        return new Ticket(
            r.get("id", Long.class) != null ? r.get("id", Long.class) : 0L,
            r.asString("code"), r.asString("name"), r.asString("invest_style"),
            r.asString("decision"),
            r.asInt("confidence") != null ? r.asInt("confidence") : 0,
            r.asString("invalidation"), r.asString("condition_type"),
            level != null ? new BigDecimal(level) : null,
            r.asString("direction"),
            r.asString("created_at"), r.asString("due_date"),
            r.asString("verdict"), r.asString("note"));
    }
}
