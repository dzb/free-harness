package com.jujin.harness.factor.dsl;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 因子 DSL 求值器：只执行白名单 AST；时间序列按 code、截面函数按 date。
 *
 * <p>null 严格传播（fill_null/is_null/if 例外）；非法数学输入 → null。
 */
public final class FactorDslEvaluator {

    public static final int MIN_CROSS_SECTION = 20;
    public static final int MIN_GROUP_SAMPLE = 5;

    private record Result(Map<String, Map<String, Double>> values, int nulls) {}

    private final FactorDataProvider provider;
    private Map<String, String> paramTypes = Map.of();
    private int nulls;

    public FactorDslEvaluator(FactorDataProvider provider) {
        this.provider = provider;
    }

    /** 对 dates×codes 求值并做最终归一化；返回 date → code → 0..100 值。 */
    public Map<String, Map<String, Double>> evaluate(FactorAst.ParsedFactor f,
                                                     Map<String, Double> params,
                                                     List<String> codes,
                                                     List<String> dates) {
        var out = new LinkedHashMap<String, Map<String, Double>>();
        var types = new LinkedHashMap<String, String>();
        for (var p : f.params()) types.put(p.name(), p.type());
        this.paramTypes = types;
        nulls = 0;
        for (String date : dates) {
            var vec = eval(f.value(), date, codes, params);
            var normalized = normalize(vec, f.normalize());
            var row = new LinkedHashMap<String, Double>();
            for (String c : codes) {
                Double v = normalized.get(c);
                if (v == null) nulls++;
                else row.put(c, v);
            }
            if (!row.isEmpty()) out.put(date, row);
        }
        return out;
    }

    public int nullCount() { return nulls; }

    // ── 向量求值（code → Val；null 用 null 表示）──────────────

    private Map<String, Val> eval(FactorAst.Expr e, String date, List<String> codes,
                                  Map<String, Double> params) {
        var out = new LinkedHashMap<String, Val>();
        if (e instanceof FactorAst.Num n) {
            for (String c : codes) out.put(c, new Num(n.value()));
            return out;
        }
        if (e instanceof FactorAst.BoolLit b) {
            for (String c : codes) out.put(c, new BoolV(b.value()));
            return out;
        }
        if (e instanceof FactorAst.ParamRef p) {
            Double v = params.get(p.name());
            boolean bool = "bool".equals(paramTypes.get(p.name()));
            for (String c : codes) {
                out.put(c, v == null ? null : bool ? new BoolV(v != 0) : new Num(v));
            }
            return out;
        }
        if (e instanceof FactorAst.Field f) {
            var t = FactorDslChecker.FIELDS.get(f.name());
            for (String c : codes) {
                if (t == FactorAst.Type.CATEGORY) {
                    String cat = provider.category(c, date, f.name());
                    out.put(c, cat == null ? null : new Cat(cat));
                } else if (t == FactorAst.Type.BOOL) {
                    Double v = provider.value(c, date, f.name());
                    out.put(c, v == null ? null : new BoolV(v != 0));
                } else {
                    Double v = provider.value(c, date, f.name());
                    out.put(c, v == null ? null : new Num(v));
                }
            }
            return out;
        }
        if (e instanceof FactorAst.Unary u) {
            var a = eval(u.operand(), date, codes, params);
            for (String c : codes) {
                var v = a.get(c);
                if (u.op().equals("not")) {
                    out.put(c, v instanceof BoolV b ? new BoolV(!b.v) : null);
                } else {
                    out.put(c, v instanceof Num n ? new Num(-n.v) : null);
                }
            }
            return out;
        }
        if (e instanceof FactorAst.Binary b) {
            var l = eval(b.left(), date, codes, params);
            var r = eval(b.right(), date, codes, params);
            for (String c : codes) out.put(c, binary(b.op(), l.get(c), r.get(c)));
            return out;
        }
        if (e instanceof FactorAst.Call call) {
            return call(call, date, codes, params);
        }
        for (String c : codes) out.put(c, null);
        return out;
    }

    private Val binary(String op, Val l, Val r) {
        if (op.equals("and") || op.equals("or")) {
            BoolV a = l instanceof BoolV x ? x : null;
            BoolV b = r instanceof BoolV y ? y : null;
            if (op.equals("and")) {
                if ((a != null && !a.v) || (b != null && !b.v)) return new BoolV(false);
                if (a != null && a.v && b != null && b.v) return new BoolV(true);
                return null;
            }
            if ((a != null && a.v) || (b != null && b.v)) return new BoolV(true);
            if (a != null && !a.v && b != null && !b.v) return new BoolV(false);
            return null;
        }
        if (op.equals("==") || op.equals("!=")) {
            if (l == null || r == null) return null;
            boolean eq;
            if (l instanceof Cat a && r instanceof Cat b) eq = a.v.equals(b.v);
            else if (l instanceof Num a && r instanceof Num b) eq = a.v == b.v;
            else if (l instanceof BoolV a && r instanceof BoolV b) eq = a.v == b.v;
            else return null;
            return new BoolV(op.equals("==") == eq);
        }
        Num a = l instanceof Num x ? x : null;
        Num b = r instanceof Num y ? y : null;
        if (a == null || b == null) return null;
        return switch (op) {
            case "+" -> new Num(a.v + b.v);
            case "-" -> new Num(a.v - b.v);
            case "*" -> new Num(a.v * b.v);
            case "/" -> b.v == 0 ? null : new Num(a.v / b.v);
            case "%" -> b.v == 0 ? null : new Num(a.v % b.v);
            case "<" -> new BoolV(a.v < b.v);
            case "<=" -> new BoolV(a.v <= b.v);
            case ">" -> new BoolV(a.v > b.v);
            case ">=" -> new BoolV(a.v >= b.v);
            default -> null;
        };
    }

    private Map<String, Val> call(FactorAst.Call c, String date, List<String> codes,
                                  Map<String, Double> params) {
        var out = new LinkedHashMap<String, Val>();
        String name = c.name();
        if (name.equals("if")) {
            var cond = eval(c.args().get(0), date, codes, params);
            // 惰性：只对条件确定的 code 求值被选分支。
            var trueCodes = new ArrayList<String>();
            var falseCodes = new ArrayList<String>();
            for (String code : codes) {
                var cv = cond.get(code);
                if (cv instanceof BoolV bv) {
                    if (bv.v) trueCodes.add(code);
                    else falseCodes.add(code);
                }
            }
            var a = trueCodes.isEmpty() ? Map.<String, Val>of()
                : eval(c.args().get(1), date, trueCodes, params);
            var b = falseCodes.isEmpty() ? Map.<String, Val>of()
                : eval(c.args().get(2), date, falseCodes, params);
            for (String code : codes) {
                if (cond.get(code) instanceof BoolV bv) {
                    out.put(code, bv.v ? a.get(code) : b.get(code));
                } else out.put(code, null);
            }
            return out;
        }
        if (name.equals("is_null")) {
            var x = eval(c.args().get(0), date, codes, params);
            for (String code : codes) out.put(code, new BoolV(x.get(code) == null));
            return out;
        }
        if (name.equals("fill_null")) {
            var x = eval(c.args().get(0), date, codes, params);
            var y = eval(c.args().get(1), date, codes, params);
            for (String code : codes) out.put(code, x.get(code) != null ? x.get(code) : y.get(code));
            return out;
        }
        if (name.equals("ts_corr")) {
            for (String code : codes) out.put(code, tsCorr(c, code, date, params));
            return out;
        }
        if (isTs(name)) {
            for (String code : codes) out.put(code, ts(name, c, code, date, params));
            return out;
        }
        if (isCross(name)) {
            var a = eval(c.args().get(0), date, codes, params);
            Map<String, String> groups = null;
            if (c.args().size() > 1) {
                var g = eval(c.args().get(1), date, codes, params);
                groups = new LinkedHashMap<>();
                for (String code : codes) {
                    var v = g.get(code);
                    if (v instanceof Cat cat) groups.put(code, cat.v);
                }
            }
            return cross(name, a, groups, c, date, codes, params);
        }
        // math1 / min/max / clip / winsorize
        var args = new ArrayList<Map<String, Val>>();
        for (var a : c.args()) args.add(eval(a, date, codes, params));
        for (String code : codes) {
            var vals = new ArrayList<Val>();
            for (var m : args) vals.add(m.get(code));
            out.put(code, math(name, vals));
        }
        return out;
    }

    private Val ts(String name, FactorAst.Call c, String code, String date,
                   Map<String, Double> params) {
        String field = c.args().get(0) instanceof FactorAst.Field f ? f.name() : null;
        if (field == null) return null;
        int n = window(c.args().get(1), params);
        if (n < 1) return null;
        int need = name.equals("lag") || name.equals("delta") || name.equals("pct_change")
            ? n + 1 : n;
        var s = provider.series(code, date, field, need);
        if (s == null || s.size() < need) return null;
        for (Double v : s) if (v == null) return null;
        return switch (name) {
            case "lag" -> new Num(s.get(0));
            case "delta" -> new Num(s.get(s.size() - 1) - s.get(0));
            case "pct_change" -> s.get(0) == 0 ? null
                : new Num(s.get(s.size() - 1) / s.get(0) - 1);
            case "ts_mean" -> new Num(mean(s));
            case "ts_std" -> n < 2 ? null : std(s) == 0 ? new Num(0) : new Num(std(s));
            case "ts_min" -> new Num(s.stream().mapToDouble(Double::doubleValue).min().orElse(0));
            case "ts_max" -> new Num(s.stream().mapToDouble(Double::doubleValue).max().orElse(0));
            case "ts_sum" -> new Num(s.stream().mapToDouble(Double::doubleValue).sum());
            case "ts_rank" -> new Num(tsRank(s));
            case "ts_zscore" -> {
                double sd = std(s);
                yield sd == 0 ? null : new Num((s.get(s.size() - 1) - mean(s)) / sd);
            }
            default -> null;
        };
    }

    private Val tsCorr(FactorAst.Call c, String code, String date, Map<String, Double> params) {
        String x = c.args().get(0) instanceof FactorAst.Field f ? f.name() : null;
        String y = c.args().get(1) instanceof FactorAst.Field g ? g.name() : null;
        if (x == null || y == null) return null;
        int n = window(c.args().get(2), params);
        if (n < 3 || n > 250) return null;
        var sx = provider.series(code, date, x, n);
        var sy = provider.series(code, date, y, n);
        if (sx == null || sy == null || sx.size() < n || sy.size() < n) return null;
        double mx = mean(sx), my = mean(sy), num = 0, dx = 0, dy = 0;
        for (int i = 0; i < n; i++) {
            if (sx.get(i) == null || sy.get(i) == null) return null;
            double a = sx.get(i) - mx, b = sy.get(i) - my;
            num += a * b; dx += a * a; dy += b * b;
        }
        if (dx == 0 || dy == 0) return null;
        return new Num(num / Math.sqrt(dx * dy));
    }

    private Map<String, Val> cross(String name, Map<String, Val> a, Map<String, String> groups,
                                   FactorAst.Call c, String date, List<String> codes,
                                   Map<String, Double> params) {
        var out = new LinkedHashMap<String, Val>();
        if (name.equals("winsorize")) {
            var nums = new ArrayList<Double>();
            for (String code : codes) {
                var v = a.get(code);
                if (v instanceof Num n) nums.add(n.v);
            }
            if (nums.size() < 2) return out;
            var sortedNums = new ArrayList<>(nums);
            java.util.Collections.sort(sortedNums);
            var pVal = eval(c.args().get(1), date, codes, params);
            for (String code : codes) {
                var v = a.get(code);
                var pv = pVal.get(code);
                if (!(v instanceof Num n) || !(pv instanceof Num p) || p.v < 0 || p.v >= 0.5) {
                    out.put(code, null);
                    continue;
                }
                double lo = sortedNums.get((int) Math.floor(p.v * (sortedNums.size() - 1)));
                double hi = sortedNums.get((int) Math.ceil((1 - p.v) * (sortedNums.size() - 1)));
                out.put(code, new Num(Math.max(lo, Math.min(hi, n.v))));
            }
            return out;
        }
        if (name.equals("rank") || name.equals("zscore")) {
            var nums = new LinkedHashMap<String, Double>();
            for (String code : codes) {
                var v = a.get(code);
                if (v instanceof Num n) nums.put(code, n.v);
            }
            if (nums.size() < MIN_CROSS_SECTION) {
                for (String code : codes) out.put(code, null);
                return out;
            }
            double mean = nums.values().stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double sd = std(nums.values().stream().toList());
            var fractions = "rank".equals(name) ? rankFractions(nums) : Map.<String, Double>of();
            for (String code : codes) {
                Double v = nums.get(code);
                if (v == null) { out.put(code, null); continue; }
                if (name.equals("rank")) {
                    out.put(code, new Num(fractions.getOrDefault(code, 0.5)));
                } else {
                    out.put(code, new Num(sd == 0 ? 0 : (v - mean) / sd));
                }
            }
            return out;
        }
        if (name.startsWith("group_")) {
            var byGroup = new LinkedHashMap<String, List<String>>();
            for (String code : codes) {
                var g = groups == null ? null : groups.get(code);
                if (g == null) continue;
                byGroup.computeIfAbsent(g, k -> new ArrayList<>()).add(code);
            }
            for (String code : codes) out.put(code, null);
            for (var entry : byGroup.entrySet()) {
                var members = entry.getValue();
                var nums = new LinkedHashMap<String, Double>();
                for (String code : members) {
                    var v = a.get(code);
                    if (v instanceof Num n) nums.put(code, n.v);
                }
                if (nums.size() < MIN_GROUP_SAMPLE) continue;
                double mean = nums.values().stream().mapToDouble(Double::doubleValue).average().orElse(0);
                double sd = std(nums.values().stream().toList());
                var fractions = name.equals("group_rank")
                    ? rankFractions(nums) : Map.<String, Double>of();
                for (var e2 : nums.entrySet()) {
                    if (name.equals("group_rank")) {
                        out.put(e2.getKey(), new Num(fractions.getOrDefault(e2.getKey(), 0.5)));
                    } else {
                        out.put(e2.getKey(), new Num(sd == 0 ? null : (e2.getValue() - mean) / sd));
                    }
                }
            }
            return out;
        }
        return out;
    }

    private Val math(String name, List<Val> vals) {
        if (name.equals("min") || name.equals("max")) {
            Num best = null;
            for (var v : vals) {
                if (!(v instanceof Num n)) return null;
                if (best == null || (name.equals("min") ? n.v < best.v : n.v > best.v)) best = n;
            }
            return best;
        }
        if (name.equals("winsorize")) {
            if (!(vals.get(0) instanceof Num x) || !(vals.get(1) instanceof Num p)) return null;
            if (p.v < 0 || p.v >= 0.5) return null;
            var list = new ArrayList<Double>();
            // winsorize 需要截面样本：单值场景退化为原值（截面求值在 cross 中处理）
            list.add(x.v);
            return new Num(x.v);
        }
        if (name.equals("clip")) {
            if (!(vals.get(0) instanceof Num x) || !(vals.get(1) instanceof Num lo)
                || !(vals.get(2) instanceof Num hi)) return null;
            return new Num(Math.max(lo.v, Math.min(hi.v, x.v)));
        }
        if (!(vals.get(0) instanceof Num x)) return null;
        double v = x.v;
        return switch (name) {
            case "abs" -> new Num(Math.abs(v));
            case "sqrt" -> v < 0 ? null : new Num(Math.sqrt(v));
            case "log" -> v <= 0 ? null : new Num(Math.log(v));
            case "exp" -> new Num(Math.exp(v));
            case "sign" -> new Num(Math.signum(v));
            default -> null;
        };
    }

    private Map<String, Double> normalize(Map<String, Val> vec, String how) {
        var nums = new LinkedHashMap<String, Double>();
        for (var e : vec.entrySet()) {
            if (e.getValue() instanceof Num n) nums.put(e.getKey(), n.v);
        }
        var out = new LinkedHashMap<String, Double>();
        if (nums.size() < MIN_CROSS_SECTION) return out;
        double mean = nums.values().stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double sd = std(nums.values().stream().toList());
        var fractions = "rank".equals(how) ? rankFractions(nums) : Map.<String, Double>of();
        for (var e : nums.entrySet()) {
            double v = e.getValue();
            if ("zscore".equals(how)) {
                double z = sd == 0 ? 0 : (v - mean) / sd;
                z = Math.max(-3, Math.min(3, z));
                out.put(e.getKey(), 50 + z / 3 * 50);
            } else {
                out.put(e.getKey(), fractions.getOrDefault(e.getKey(), 0.5) * 100.0);
            }
        }
        return out;
    }

    /**
     * 截面百分位（0–1，并列取平均秩）：排序一次后 O(n log n)，
     * rank / normalize / group_rank 复用（消除 O(n²)）。
     */
    static Map<String, Double> rankFractions(Map<String, Double> nums) {
        if (nums == null || nums.isEmpty()) return Map.of();
        var codes = new ArrayList<>(nums.keySet());
        codes.sort((a, b) -> Double.compare(nums.get(a), nums.get(b)));
        int n = codes.size();
        var out = new LinkedHashMap<String, Double>();
        if (n == 1) { out.put(codes.get(0), 0.5); return out; }
        if (nums.values().stream().distinct().count() == 1) {
            for (String c : codes) out.put(c, 0.5);
            return out;
        }
        int i = 0;
        while (i < n) {
            int j = i;
            while (j + 1 < n && nums.get(codes.get(j + 1)).doubleValue()
                    == nums.get(codes.get(i)).doubleValue()) j++;
            double avgRank = (i + j) / 2.0;
            double p = avgRank / (n - 1);
            for (int k = i; k <= j; k++) out.put(codes.get(k), p);
            i = j + 1;
        }
        return out;
    }

    static double tsRank(List<Double> s) {
        if (s.size() == 1) return 0.5;  // no ordering information
        double last = s.get(s.size() - 1);
        var vals = s.subList(0, s.size() - 1);
        long less = vals.stream().filter(x -> x < last).count();
        long equal = vals.stream().filter(x -> x == last).count();
        return (less + equal / 2.0) / (s.size() - 1);
    }

    private static double mean(List<Double> s) {
        return s.stream().mapToDouble(Double::doubleValue).average().orElse(0);
    }

    private static double std(List<Double> s) {
        if (s.size() < 2) return 0;
        double m = mean(s);
        double sum = 0;
        for (double v : s) sum += (v - m) * (v - m);
        return Math.sqrt(sum / (s.size() - 1));
    }

    /** 窗口值：运行时校验整数且 1..250；非法返回 -1（求值器按 null 处理）。 */
    private int window(FactorAst.Expr e, Map<String, Double> params) {
        double raw;
        if (e instanceof FactorAst.Num n) raw = n.value();
        else if (e instanceof FactorAst.ParamRef p) {
            Double v = params.get(p.name());
            if (v == null) return -1;
            raw = v;
        } else return -1;
        if (raw != Math.rint(raw) || raw < 1 || raw > 250) return -1;
        return (int) raw;
    }

    private static boolean isTs(String name) {
        return name.startsWith("ts_") || name.equals("lag") || name.equals("delta")
            || name.equals("pct_change");
    }

    private static boolean isCross(String name) {
        return name.equals("rank") || name.equals("zscore") || name.equals("winsorize")
            || name.startsWith("group_");
    }

    private sealed interface Val {}
    private record Num(double v) implements Val {}
    private record BoolV(boolean v) implements Val {}
    private record Cat(String v) implements Val {}
}
