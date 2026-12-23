package com.jujin.harness.factor.dsl;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 因子 DSL 静态校验：字段/函数/参数/类型/资源上限。
 *
 * <p>只做静态检查，不读取行情、不执行求值。
 */
public final class FactorDslChecker {

    public static final Map<String, FactorAst.Type> FIELDS = new LinkedHashMap<>();
    /** v1 生产数据视图实际支持的字段；其余字段静态拒绝（不保留空承诺）。 */
    public static final Set<String> SUPPORTED = Set.of(
        "open", "high", "low", "close", "pre_close", "volume", "amount", "return_1d", "vwap",
        "roe", "gross_margin", "net_margin", "debt_ratio", "current_ratio",
        "eps_growth", "revenue_growth", "revenue", "net_profit");
    public static final int MIN_HISTORY_LIMIT = 400;
    public static final int MAX_WINDOW = 250;

    static {
        for (String f : List.of("open", "high", "low", "close", "pre_close", "volume",
            "amount", "turnover", "return_1d", "vwap",
            "pe_ttm", "pb", "ps_ttm", "roe", "gross_margin", "net_margin",
            "debt_ratio", "current_ratio", "eps_growth", "revenue_growth",
            "dividend_yield", "market_cap", "revenue", "net_profit",
            "operating_cashflow")) {
            FIELDS.put(f, FactorAst.Type.NUMBER);
        }
        FIELDS.put("industry", FactorAst.Type.CATEGORY);
        FIELDS.put("board", FactorAst.Type.CATEGORY);
        FIELDS.put("is_st", FactorAst.Type.BOOL);
    }

    /** 校验报告。 */
    public record Report(boolean ok, List<FactorAst.ParseError> errors, int maxWindow,
                         int minHistory, String normalize, String functionSummary,
                         List<String> windowParams) {}

    private static final Set<String> TS_FUNCS = Set.of("lag", "delta", "pct_change", "ts_mean",
        "ts_std", "ts_min", "ts_max", "ts_sum", "ts_rank", "ts_zscore");
    private static final Set<String> TS_CORR = Set.of("ts_corr");
    private static final Set<String> MATH1 = Set.of("abs", "sqrt", "log", "exp", "sign",
        "rank", "zscore", "is_null");
    private static final Set<String> MATH2 = Set.of("winsorize", "group_rank", "group_zscore",
        "fill_null");
    private static final Set<String> MATH_MIN2 = Set.of("min", "max");
    private static final Set<String> CLIP = Set.of("clip");
    private static final Set<String> IF = Set.of("if");

    private final List<FactorAst.ParseError> errors = new ArrayList<>();
    private final Map<String, FactorAst.ParamDecl> params = new LinkedHashMap<>();
    private final Set<String> used = new java.util.LinkedHashSet<>();
    private final Set<String> windowParams = new java.util.LinkedHashSet<>();
    private int maxWindow;

    public static Report check(FactorAst.ParsedFactor f) {
        var c = new FactorDslChecker();
        c.collectParams(f);
        var type = c.visit(f.value());
        if (type != FactorAst.Type.NUMBER) {
            c.error("TYPE_ERROR", "value 必须是 number 类型（当前 " + type.name().toLowerCase()
                + "）", 1, 1);
        }
        int minHistory = f.minHistory() != null ? f.minHistory() : c.maxWindow + 5;
        if (minHistory > MIN_HISTORY_LIMIT) {
            c.error("LIMIT_EXCEEDED", "min_history 超过 400", 1, 1);
        }
        if (!c.errors.isEmpty()) {
            return new Report(false, List.copyOf(c.errors), c.maxWindow, minHistory,
                f.normalize(), "", List.copyOf(c.windowParams));
        }
        String summary = c.maxWindow > 0 ? "maxWindow=" + c.maxWindow : "no_window";
        return new Report(true, List.of(), c.maxWindow, minHistory, f.normalize(), summary,
            List.copyOf(c.windowParams));
    }

    private void collectParams(FactorAst.ParsedFactor f) {
        for (var p : f.params()) {
            if (params.containsKey(p.name())) {
                error("TYPE_ERROR", "重复参数: " + p.name(), 1, 1);
                continue;
            }
            if (FIELDS.containsKey(p.name())) {
                error("TYPE_ERROR", "参数名不得与字段冲突: " + p.name(), 1, 1);
            }
            if (p.type().equals("bool") && p.hasRange()) {
                error("TYPE_ERROR", "bool 参数不支持范围", 1, 1);
            }
            if (p.hasRange() && p.defaultValue() instanceof Number n) {
                double v = n.doubleValue();
                if (v < p.min() || v > p.max()) {
                    error("PARAM_OUT_OF_RANGE", "参数 $" + p.name() + " 的默认值超出声明范围", 1, 1);
                }
            }
            params.put(p.name(), p);
        }
    }

    private FactorAst.Type visit(FactorAst.Expr e) {
        if (e == null) return FactorAst.Type.NULL;
        if (e instanceof FactorAst.Num) return FactorAst.Type.NUMBER;
        if (e instanceof FactorAst.BoolLit) return FactorAst.Type.BOOL;
        if (e instanceof FactorAst.Field field) {
            var t = FIELDS.get(field.name());
            if (t == null) {
                error("UNKNOWN_FIELD", "未知字段: " + field.name(), 1, 1);
                return FactorAst.Type.NULL;
            }
            if (!SUPPORTED.contains(field.name())) {
                error("UNSUPPORTED_FIELD", "v1 暂不支持字段: " + field.name(), 1, 1);
                return FactorAst.Type.NULL;
            }
            return t;
        }
        if (e instanceof FactorAst.ParamRef ref) {
            var p = params.get(ref.name());
            if (p == null) {
                error("UNKNOWN_PARAM", "未知参数: $" + ref.name(), 1, 1);
                return FactorAst.Type.NULL;
            }
            used.add(ref.name());
            return switch (p.type()) {
                case "int", "float" -> FactorAst.Type.NUMBER;
                case "bool" -> FactorAst.Type.BOOL;
                default -> FactorAst.Type.NULL;
            };
        }
        if (e instanceof FactorAst.Unary u) {
            var t = visit(u.operand());
            if (u.op().equals("not")) {
                requireBool(t, "not");
                return FactorAst.Type.BOOL;
            }
            requireNumber(t, "一元 -");
            return FactorAst.Type.NUMBER;
        }
        if (e instanceof FactorAst.Binary b) {
            var l = visit(b.left());
            var r = visit(b.right());
            switch (b.op()) {
                case "and", "or" -> {
                    requireBool(l, b.op());
                    requireBool(r, b.op());
                    return FactorAst.Type.BOOL;
                }
                case "==", "!=" -> {
                    if ((l == FactorAst.Type.CATEGORY) != (r == FactorAst.Type.CATEGORY)) {
                        error("TYPE_ERROR", "category 只能与 category 比较", 1, 1);
                    }
                    return FactorAst.Type.BOOL;
                }
                case "<", "<=", ">", ">=" -> {
                    requireNumber(l, b.op());
                    requireNumber(r, b.op());
                    return FactorAst.Type.BOOL;
                }
                default -> {
                    requireNumber(l, b.op());
                    requireNumber(r, b.op());
                    return FactorAst.Type.NUMBER;
                }
            }
        }
        if (e instanceof FactorAst.Call call) return visitCall(call);
        return FactorAst.Type.NULL;
    }

    private FactorAst.Type visitCall(FactorAst.Call c) {
        String name = c.name();
        int n = c.args().size();
        if (TS_FUNCS.contains(name)) {
            if (n != 2) { arity(name, "2"); return FactorAst.Type.NUMBER; }
            if (!(c.args().get(0) instanceof FactorAst.Field)) {
                error("TYPE_ERROR", name + " 第一参数必须是字段", 1, 1);
                return FactorAst.Type.NUMBER;
            }
            if (visit(c.args().get(0)) == FactorAst.Type.CATEGORY) {
                error("TYPE_ERROR", name + " 不接受 category", 1, 1);
            }
            requireNumber(visit(c.args().get(0)), name);
            checkWindow(c.args().get(1), name);
            return FactorAst.Type.NUMBER;
        }
        if (TS_CORR.contains(name)) {
            if (n != 3) { arity(name, "3"); return FactorAst.Type.NUMBER; }
            if (!(c.args().get(0) instanceof FactorAst.Field)
                || !(c.args().get(1) instanceof FactorAst.Field)) {
                error("TYPE_ERROR", name + " 前两参数必须是字段", 1, 1);
                return FactorAst.Type.NUMBER;
            }
            requireNumber(visit(c.args().get(0)), name);
            requireNumber(visit(c.args().get(1)), name);
            checkWindow(c.args().get(2), name);
            return FactorAst.Type.NUMBER;
        }
        if (MATH1.contains(name)) {
            if (n != 1) { arity(name, "1"); return FactorAst.Type.NUMBER; }
            var t = visit(c.args().get(0));
            if (name.equals("is_null")) return FactorAst.Type.BOOL;
            requireNumber(t, name);
            return FactorAst.Type.NUMBER;
        }
        if (MATH2.contains(name)) {
            if (n != 2) { arity(name, "2"); return FactorAst.Type.NUMBER; }
            var first = visit(c.args().get(0));
            var second = visit(c.args().get(1));
            if (name.startsWith("group_")) {
                requireNumber(first, name);
                if (second != FactorAst.Type.CATEGORY) {
                    error("TYPE_ERROR", name + " 第二参数需要 category", 1, 1);
                }
            } else if (name.equals("winsorize")) {
                requireNumber(first, name);
                requireNumber(second, name);
            } else {   // fill_null
                return first == FactorAst.Type.NULL ? second : first;
            }
            return FactorAst.Type.NUMBER;
        }
        if (MATH_MIN2.contains(name)) {
            if (n < 2) { arity(name, ">=2"); return FactorAst.Type.NUMBER; }
            for (var a : c.args()) requireNumber(visit(a), name);
            return FactorAst.Type.NUMBER;
        }
        if (CLIP.contains(name)) {
            if (n != 3) { arity(name, "3"); return FactorAst.Type.NUMBER; }
            for (var a : c.args()) requireNumber(visit(a), name);
            return FactorAst.Type.NUMBER;
        }
        if (IF.contains(name)) {
            if (n != 3) { arity(name, "3"); return FactorAst.Type.NUMBER; }
            var cond = visit(c.args().get(0));
            if (cond != FactorAst.Type.BOOL) {
                error("TYPE_ERROR", "if 第一参数必须是 bool", 1, 1);
            }
            var a = visit(c.args().get(1));
            var b = visit(c.args().get(2));
            if (a != b) {
                error("TYPE_ERROR", "if 两个分支类型必须一致: " + a + " vs " + b, 1, 1);
            }
            return a;
        }
        error("UNKNOWN_FUNCTION", "未知函数: " + name, 1, 1);
        return FactorAst.Type.NULL;
    }

    private void checkWindow(FactorAst.Expr e, String fn) {
        int n;
        if (e instanceof FactorAst.Num num) {
            if (num.value() != Math.floor(num.value())) {
                error("TYPE_ERROR", fn + " 窗口必须是整数", 1, 1);
                return;
            }
            n = (int) num.value();
        } else if (e instanceof FactorAst.ParamRef ref) {
            var p = params.get(ref.name());
            if (p == null || !p.type().equals("int")) {
                error("TYPE_ERROR", fn + " 窗口需要 int 参数", 1, 1);
                return;
            }
            used.add(ref.name());
            windowParams.add(ref.name());
            n = p.defaultValue() instanceof Number d ? d.intValue() : 1;
        } else {
            error("TYPE_ERROR", fn + " 窗口必须是整数字面量或 int 参数", 1, 1);
            return;
        }
        if (n < 1 || n > MAX_WINDOW) {
            error("PARAM_OUT_OF_RANGE", fn + " 窗口需在 1..250", 1, 1);
        }
        maxWindow = Math.max(maxWindow, n);
    }

    private void requireNumber(FactorAst.Type t, String what) {
        if (t == FactorAst.Type.BOOL || t == FactorAst.Type.CATEGORY) {
            error("TYPE_ERROR", what + " 需要 number", 1, 1);
        }
    }

    private void requireBool(FactorAst.Type t, String what) {
        if (t != FactorAst.Type.BOOL) error("TYPE_ERROR", what + " 需要 bool", 1, 1);
    }

    private void arity(String fn, String expected) {
        error("INVALID_ARGUMENT", fn + " 参数个数应为 " + expected, 1, 1);
    }

    private void error(String code, String message, int line, int col) {
        errors.add(new FactorAst.ParseError(code, message, line, col));
    }

    /** 按实际参数值计算表达式的最大时间窗口（用于 provider 回看裁剪）。 */
    public static int effectiveMaxWindow(FactorAst.ParsedFactor f, Map<String, Double> params) {
        int[] max = {0};
        walkWindow(f.value(), params, max);
        return max[0];
    }

    private static void walkWindow(FactorAst.Expr e, Map<String, Double> params, int[] max) {
        if (e instanceof FactorAst.Call c) {
            String n = c.name();
            if (n.equals("ts_corr")) {
                if (c.args().size() >= 3) max[0] = Math.max(max[0], windowValue(c.args().get(2), params));
            } else if (TS_FUNCS.contains(n)) {
                if (c.args().size() >= 2) max[0] = Math.max(max[0], windowValue(c.args().get(1), params));
            }
            for (var a : c.args()) walkWindow(a, params, max);
        } else if (e instanceof FactorAst.Binary b) {
            walkWindow(b.left(), params, max); walkWindow(b.right(), params, max);
        } else if (e instanceof FactorAst.Unary u) {
            walkWindow(u.operand(), params, max);
        }
    }

    private static int windowValue(FactorAst.Expr e, Map<String, Double> params) {
        if (e instanceof FactorAst.Num n) return (int) n.value();
        if (e instanceof FactorAst.ParamRef p) {
            Double v = params == null ? null : params.get(p.name());
            return v == null ? 0 : v.intValue();
        }
        return 0;
    }
}
