#!/usr/bin/env python3
"""
PM 决策质量评测：基线（历史 jsonl，按日期切分）vs 新跑（API 结果 json）。

指标（用于回答"决断力是否提升 / 成本是否下降"类问题）：
  - tier entropy      : 5 档决策实际使用了几档（基线曾退化到 2/5）
  - confidence spread : 置信度 sd/range（基线曾挤在 60-78）
  - invalidation cover: 带显式失效条件的决策占比（字段或措辞）
  - HOLD share        : 退守率
  - reasoning depth   : 论证长度
  - self-consistency  : 决策×仓位一致性（BUY 应有仓、SELL 应为 0）

用法:
  python3 scripts/pm_eval.py <baseline_glob> <new_glob> [baseline_cutoff_date]
  # 例:
  # python3 scripts/pm_eval.py "$HOME/.free-harness/store/diagnosis/history/*.jsonl" \
  #   "${TMPDIR:-/tmp}/eval_new/*.json" "2026-09-01"

注意: 新跑的 API 结果会追加进同一批历史 jsonl（同日去重守卫放行不同 fingerprint），
所以基线必须按日期切分（第 3 参数），不能按文件切分。
"""
import sys, json, glob, math, collections

TIERS = ["BUY", "OVERWEIGHT", "HOLD", "UNDERWEIGHT", "SELL"]
HEDGE = ["可能", "或许", "或将", "不排除", "需要关注", "值得关注", "有待", "尚需",
         "总体而言", "不确定性", "一定程度上"]
INVALIDATION_WORDS = ["失效", "证伪", "推翻"]


def load_api(pattern):
    rows = []
    for f in sorted(glob.glob(pattern)):
        try:
            d = json.load(open(f, encoding="utf-8"))
        except Exception:
            continue
        if "decision" in d:
            rows.append(d)
    return rows


def load_history(pattern, before_date=None):
    """读历史 jsonl；before_date 用于把同文件里晚于该日期的新跑记录剔除。"""
    rows = []
    for f in sorted(glob.glob(pattern)):
        for line in open(f, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            try:
                r = json.loads(line)
            except Exception:
                continue
            if before_date and (r.get("date") or "") >= before_date:
                continue
            rows.append(r)
    return rows


def entropy(counter, n):
    h = 0.0
    for v in counter.values():
        if v:
            p = v / n
            h -= p * math.log(p, 2)
    return h


def _sd(xs):
    if not xs:
        return None
    m = sum(xs) / len(xs)
    return round(math.sqrt(sum((x - m) ** 2 for x in xs) / len(xs)), 1)


def stats(rows):
    n = len(rows)
    if not n:
        return None
    dec = collections.Counter(r.get("decision") for r in rows)
    conf = [r.get("confidence") for r in rows if isinstance(r.get("confidence"), (int, float))]
    pos = [r.get("position") for r in rows if isinstance(r.get("position"), (int, float))]
    reasons = [r.get("reasoning") or "" for r in rows]
    inval = sum(1 for r in rows
                if (r.get("invalidation") or "").strip()
                or any(w in (r.get("reasoning") or "") for w in INVALIDATION_WORDS))
    hedge = sum(sum(1 for w in HEDGE if w in t) for t in reasons)
    bad = 0
    for r in rows:
        d, p = r.get("decision"), r.get("position")
        if not isinstance(p, (int, float)):
            continue
        if d in ("BUY", "OVERWEIGHT") and p == 0:
            bad += 1
        if d in ("SELL", "UNDERWEIGHT") and p > 10:
            bad += 1
    return {
        "n": n,
        "tiers_used": len([t for t in TIERS if dec.get(t)]),
        "tier_entropy": round(entropy(dec, n), 3),
        "buy_hold_only": dec.get("BUY", 0) + dec.get("HOLD", 0) == n,
        "dist": {t: dec.get(t, 0) for t in TIERS},
        "hold_pct": round(100 * dec.get("HOLD", 0) / n, 1),
        "conf_min": min(conf) if conf else None,
        "conf_max": max(conf) if conf else None,
        "conf_span": (max(conf) - min(conf)) if conf else None,
        "conf_mean": round(sum(conf) / len(conf), 1) if conf else None,
        "conf_sd": _sd(conf),
        "pos_mean": round(sum(pos) / len(pos), 1) if pos else None,
        "inval_pct": round(100 * inval / n, 1),
        "hedge_per_doc": round(hedge / n, 2),
        "reason_len_mean": round(sum(len(t) for t in reasons) / n),
        "incoherent": bad,
    }


def show(s):
    if not s:
        print("  (no data)")
        return
    print(f"  decisions      : {s['dist']}  HOLD={s['hold_pct']}%")
    print(f"  tiers used     : {s['tiers_used']}/5   entropy={s['tier_entropy']}"
          + ("   [BUY/HOLD ONLY]" if s['buy_hold_only'] else ""))
    print(f"  confidence     : mean={s['conf_mean']} sd={s['conf_sd']} "
          f"range={s['conf_min']}-{s['conf_max']} span={s['conf_span']}")
    print(f"  position mean  : {s['pos_mean']}")
    print(f"  invalidation   : {s['inval_pct']}% of decisions")
    print(f"  hedging/doc    : {s['hedge_per_doc']}")
    print(f"  reasoning chars: {s['reason_len_mean']}")
    print(f"  incoherent d/p : {s['incoherent']}")


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        sys.exit(1)
    base = load_history(sys.argv[1], before_date=sys.argv[3] if len(sys.argv) > 3 else None)
    new = load_api(sys.argv[2])
    print("=" * 62)
    print("BASELINE (pre-change history)")
    print("=" * 62)
    show(stats(base))
    print()
    print("=" * 62)
    print("NEW (post-change runs)")
    print("=" * 62)
    show(stats(new))
    b, n = stats(base), stats(new)
    if b and n:
        print()
        print("=" * 62)
        print("DELTA")
        print("=" * 62)
        print(f"  tiers used    : {b['tiers_used']} -> {n['tiers_used']}")
        print(f"  tier entropy  : {b['tier_entropy']} -> {n['tier_entropy']}")
        print(f"  conf span     : {b['conf_span']} -> {n['conf_span']}")
        print(f"  conf sd       : {b['conf_sd']} -> {n['conf_sd']}")
        print(f"  HOLD %        : {b['hold_pct']} -> {n['hold_pct']}")
        print(f"  invalidation %: {b['inval_pct']} -> {n['inval_pct']}")
        print(f"  reasoning len : {b['reason_len_mean']} -> {n['reason_len_mean']}")


if __name__ == "__main__":
    main()
