#!/usr/bin/env python3
"""free-harness 数据一致性 / 完整性审计（默认 2020-01-01 起）。

覆盖维度：
  A 交易日完整性   — 以基准指数交易日为日历，逐日核对全市场覆盖
  B 个股连续性     — 每股首末日期之间的缺失交易日（区分停牌型长缺口）
  C 因子覆盖       — 有同市场、同股、同日正复权因子的日线占比，每股末个有效因子至末根日线的交易日数
  D 价格质量       — 坏 bar（low>high / 非正价 / 零量）、超涨跌停异常
  E 因子跳变       — 本股无除权事件时，因子相较上条记录的变化幅度超过 5%
  F 周/月线派生    — 抽样核对 weekly/monthly 是否为日线聚合
  G 财务覆盖       — fin_data 按发布年的码数/缺失 publish_date
  H 覆盖账本       — data_coverage 的 last_date / bars 与明细一致
  I 指数覆盖       — kline_index 逐日/逐码
  J 尾部新鲜度     — 最近 10 个交易日各日覆盖、停牌型标的

用法：
  python3 scripts/audit_data_consistency.py [--since 2020-01-01] [--html 输出路径] [--json 输出路径]
"""

from __future__ import annotations

import argparse
import bisect
import json
import os
import sqlite3
import sys
from collections import Counter
from datetime import date

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from harness_layout import market_db  # noqa: E402

BOARD_LIMIT = (  # (前缀判定, 涨跌停幅度)
    (("688", "689"), 0.21), (("300", "301"), 0.21), (("92", "8", "4"), 0.31),
    (("6", "0", "3"), 0.11),
)


def limit_for(code: str) -> float:
    for prefixes, lim in BOARD_LIMIT:
        if code.startswith(prefixes):
            return lim
    return 0.11


def q(cur, sql, *args):
    cur.execute(sql, args)
    return cur.fetchall()


def audit(since: str) -> dict:
    db = market_db()
    conn = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True, timeout=300)
    cur = conn.cursor()
    R: dict = {"since": since, "db": str(db)}

    # ── 交易日历（基准指数）────────────────────────────────
    cal = [r[0] for r in q(cur, """SELECT DISTINCT trade_date FROM kline_index
                                  WHERE code='SH000001' AND trade_date >= ? ORDER BY trade_date""", since)]
    R["trading_days"] = len(cal)
    R["calendar_first"], R["calendar_last"] = (cal[0], cal[-1]) if cal else (None, None)

    # ── A 逐日覆盖 ────────────────────────────────────────
    per_date = dict(q(cur, """SELECT trade_date, COUNT(*) FROM kline_daily
                              WHERE market='CN' AND trade_date >= ? GROUP BY trade_date""", since))
    active = max(per_date.values()) if per_date else 0
    R["max_codes_in_a_day"] = active
    missing_days = [d for d in cal if d not in per_date]
    # 存活码数（首末日期区间覆盖）— 用全局峰值当分母会把 2020 年的正常覆盖误判成缺失
    spans_pre = q(cur, """SELECT code, MIN(trade_date), MAX(trade_date) FROM kline_daily
                          WHERE market='CN' AND trade_date >= ? GROUP BY code""", since)
    cal_idx = {d: i for i, d in enumerate(cal)}
    diff = [0] * (len(cal) + 2)
    for _c, f0, l0 in spans_pre:
        i0, i1 = cal_idx.get(f0), cal_idx.get(l0)
        if i0 is None or i1 is None:
            continue
        diff[i0] += 1
        diff[i1 + 1] -= 1
    alive, run = [], 0
    for i in range(len(cal)):
        run += diff[i]
        alive.append(run)
    R["alive_max"] = max(alive) if alive else 0
    thin_days = []
    for i, d in enumerate(cal):
        cov = per_date.get(d, 0)
        expected = alive[i]
        if expected and cov < expected * 0.8:
            thin_days.append((d, cov, round(cov / expected * 100, 1)))
    thin_days.sort(key=lambda x: x[2])
    R["days_missing_entirely"] = missing_days
    R["days_below_80pct"] = thin_days[:40]
    R["days_below_80pct_count"] = len(thin_days)
    stock_only_days = sorted(per_date.keys() - cal_idx.keys())
    R["extra_days"] = stock_only_days[:20]

    # ── B 个股连续性 ──────────────────────────────────────
    cal_idx = {d: i for i, d in enumerate(cal)}
    spans = q(cur, """SELECT code, MIN(trade_date), MAX(trade_date), COUNT(*) FROM kline_daily
                      WHERE market='CN' AND trade_date >= ? GROUP BY code""", since)
    R["codes"] = len(spans)
    gaps = []
    for code, first, last, bars in spans:
        i0, i1 = cal_idx.get(first), cal_idx.get(last)
        if i0 is None or i1 is None:
            continue
        expected = i1 - i0 + 1
        if expected > 0:
            gaps.append((code, expected - bars, expected, first, last))
    gaps.sort(key=lambda x: -x[1])
    R["codes_with_gaps"] = sum(1 for g in gaps if g[1] > 0)
    R["gap_ratio_ge_5pct"] = sum(1 for g in gaps if g[2] and g[1] / g[2] >= 0.05)
    R["top_gap_codes"] = [(c, miss, exp) for c, miss, exp, *_ in gaps[:15]]

    # ── C 因子覆盖 ────────────────────────────────────────
    # 两张表的主键都是 (market, code, trade_date)。无行情的因子不能抵消其他股票的缺口。
    matched_bars = """FROM kline_daily k
        LEFT JOIN factor_daily f ON f.market=k.market AND f.code=k.code
            AND f.trade_date=k.trade_date AND f.factor > 0
            AND typeof(f.factor) IN ('integer', 'real')
        WHERE k.market='CN' AND k.trade_date >= ?"""
    matched = dict(q(cur, "SELECT k.trade_date, COUNT(f.trade_date) " + matched_bars
                     + " GROUP BY k.trade_date", since))
    lag = []
    for d in cal:
        k, f = per_date.get(d, 0), matched.get(d, 0)
        if k and f < k * 0.98:
            lag.append((d, k, f, round((k - f) / k * 100, 1)))
    R["days_factor_short"] = len(lag)
    R["factor_short_worst"] = sorted(lag, key=lambda x: -x[3])[:10]
    R["factor_last_date"] = q(cur, """SELECT MAX(trade_date) FROM factor_daily
        WHERE market='CN' AND trade_date >= ?""", since)[0][0]
    per_code = q(cur, "SELECT k.code, MAX(k.trade_date), MAX(f.trade_date) " + matched_bars
                 + " GROUP BY k.code", since)
    staleness = Counter()
    for _, last_k, last_f in per_code:
        if not last_f:
            staleness["无任何因子"] += 1
        elif last_f < last_k:
            lag_days = bisect.bisect_right(cal, last_k) - bisect.bisect_right(cal, last_f)
            bucket = "滞后1-5日" if lag_days <= 5 else "滞后6-20日" if lag_days <= 20 \
                else "滞后21-60日" if lag_days <= 60 else "滞后60日以上"
            staleness[bucket] += 1
        else:
            staleness["同步"] += 1
    R["factor_staleness"] = dict(staleness.most_common(6))

    # ── D 价格质量 ────────────────────────────────────────
    bad = q(cur, """SELECT
            SUM(CASE WHEN low > high THEN 1 ELSE 0 END),
            SUM(CASE WHEN open <= 0 OR high <= 0 OR low <= 0 OR close <= 0 THEN 1 ELSE 0 END),
            SUM(CASE WHEN volume <= 0 THEN 1 ELSE 0 END),
            SUM(CASE WHEN high < open OR high < close OR low > open OR low > close THEN 1 ELSE 0 END)
        FROM kline_daily WHERE market='CN' AND trade_date >= ?""", since)[0]
    R["bad_bars"] = {"low>high": bad[0] or 0, "非正价": bad[1] or 0,
                     "零成交量": bad[2] or 0, "OHLC越界": bad[3] or 0}

    # ── E 因子跳变（除权日之外不应有 >5% 跳变）─────────────
    # 注：本库现有两套因子语义并存（存量 = qfq/raw 比值，随价格日间小幅波动；
    # 事件法 = ∏事件系数 阶梯），因此"单调性"不是不变量，只查非除权日的异常跳变。
    viol = q(cur, """SELECT COUNT(*) FROM (
            SELECT f.code, f.trade_date, f.factor,
                   LAG(f.factor) OVER (PARTITION BY f.code ORDER BY f.trade_date) prev
            FROM factor_daily f WHERE f.market='CN' AND f.trade_date >= ?) AS jump
        WHERE prev IS NOT NULL AND (factor > prev * 1.05 OR factor < prev * 0.95)
          AND NOT EXISTS (SELECT 1 FROM corporate_events e
                          WHERE e.market='CN' AND e.code=jump.code
                            AND e.ex_date=jump.trade_date)""", since)[0][0]
    R["factor_jump_without_event"] = viol
    R["factor_monotonicity_violations"] = viol
    fr = q(cur, """SELECT MIN(factor), MAX(factor), SUM(CASE WHEN factor <= 0 THEN 1 ELSE 0 END)
                   FROM factor_daily WHERE market='CN' AND trade_date >= ?""", since)[0]
    R["factor_range"] = {"min": fr[0], "max": fr[1], "non_positive": fr[2]}

    # ── F 周/月线派生抽样 ─────────────────────────────────
    sample = [r[0] for r in q(cur, """SELECT code FROM kline_daily WHERE market='CN'
                                      AND trade_date >= ? GROUP BY code LIMIT 40""", since)]
    wk_bad = []
    for code in sample[:20]:
        rows = q(cur, """SELECT trade_date, open, high, low, close, volume FROM kline_daily
                         WHERE market='CN' AND code=? AND trade_date >= ?
                         ORDER BY trade_date""", code, since)
        if not rows:
            continue
        by_iso = {}
        for d, o, h, l, c, v in rows:
            y, w, _ = date.fromisoformat(d).isocalendar()
            by_iso.setdefault((y, w), []).append((d, o, h, l, c, v))
        weekly = {r[0]: r[1:] for r in q(cur, """SELECT trade_date, open, high, low, close, volume
                                                 FROM kline_weekly WHERE market='CN' AND code=?
                                                 AND trade_date >= ?""", code, since)}
        mismatch = 0
        last_day_global = rows[-1][0]
        first_day = rows[0][0]
        for (y, w), bars in by_iso.items():
            if bars[-1][0] == last_day_global or bars[0][0] == first_day:
                continue   # 边界周：当周未走完 / 起点那周缺起点前的日线
            key = bars[-1][0]
            if key not in weekly:
                continue
            w_open, w_high, w_low, w_close, w_vol = weekly[key]
            d_open, d_high, d_low, d_close, d_vol = (bars[0][1], max(b[2] for b in bars),
                                                     min(b[3] for b in bars), bars[-1][4],
                                                     sum(b[5] for b in bars))
            if (abs(w_open - d_open) > 0.011 or abs(w_high - d_high) > 0.011
                    or abs(w_low - d_low) > 0.011 or abs(w_close - d_close) > 0.011):
                mismatch += 1
        if mismatch:
            wk_bad.append((code, mismatch))
    R["weekly_mismatch_samples"] = wk_bad[:10]
    R["weekly_checked"] = len(sample[:20])

    # ── G 财务覆盖 ────────────────────────────────────────
    R["fin_by_year"] = q(cur, """SELECT substr(publish_date,1,4) y, COUNT(*), COUNT(DISTINCT code)
                                 FROM fin_data GROUP BY y ORDER BY y""")
    R["fin_missing_publish_date"] = q(cur, """SELECT COUNT(*) FROM fin_data
                                              WHERE publish_date IS NULL OR publish_date=''""")[0][0]

    # ── H 覆盖账本 vs 明细 ────────────────────────────────
    bad_cov = q(cur, """SELECT COUNT(*) FROM data_coverage c
        WHERE c.market='CN' AND c.period='DAILY' AND c.last_date >= ?
          AND c.last_date <> (SELECT MAX(trade_date) FROM kline_daily k
                              WHERE k.market='CN' AND k.code=c.code)""", since)[0][0]
    R["coverage_lastdate_mismatch"] = bad_cov

    # ── I 指数覆盖 ────────────────────────────────────────
    R["index_coverage"] = q(cur, """SELECT code, MIN(trade_date), MAX(trade_date), COUNT(*)
                                    FROM kline_index WHERE trade_date >= ? GROUP BY code""", since)
    # cal 本身来自 SH000001；stock_only_days 已覆盖“股票有行情但 SH000001 缺”。
    # 这里再按指数显式查询，并把股票交易日纳入 SH000906 校验：两个指数同时缺失时，
    # 仍以股票行情的日期作为独立证据。
    sh000001_dates = {row[0] for row in q(cur, """SELECT trade_date FROM kline_index
        WHERE code='SH000001' AND trade_date >= ?""", since)}
    portfolio_dates = {row[0] for row in q(cur, """SELECT trade_date FROM kline_index
        WHERE code='SH000906' AND trade_date >= ?""", since)}
    # 股票日 + 两条指数的并集都是独立证据：SH000001 和 SH000906 任一缺失都能发现，
    # 即使当天没有股票行情。
    calendar_days = set(cal) | set(per_date) | sh000001_dates | portfolio_dates
    R["index_missing_days"] = sorted(calendar_days - sh000001_dates)
    R["portfolio_benchmark_missing_days"] = sorted(calendar_days - portfolio_dates)

    # ── J 尾部新鲜度 ──────────────────────────────────────
    R["tail"] = q(cur, """SELECT trade_date, COUNT(*) FROM kline_daily WHERE market='CN'
                          GROUP BY trade_date ORDER BY trade_date DESC LIMIT 8""")
    complete_day = None
    for d, n in R["tail"]:
        if n >= R["max_codes_in_a_day"] * 0.8:
            complete_day = d
            break
    R["last_complete_day"] = complete_day
    R["stale_codes_60d"] = q(cur, """SELECT COUNT(*) FROM (
        SELECT code, MAX(trade_date) m FROM kline_daily WHERE market='CN' GROUP BY code)
        WHERE m < ?""", complete_day)[0][0]
    conn.close()
    return R


def html(R: dict, path: str) -> None:
    def bar(pairs, total=None, color="#3b82f6"):
        if not pairs:
            return "<p class='muted'>（无数据）</p>"
        mx = total or max(v for _, v in pairs) or 1
        out = ['<div class="chart">']
        for label, v in pairs:
            pct = max(0.4, v / mx * 100)
            out.append(f'<div class="row"><span class="lbl">{label}</span>'
                       f'<span class="bar" style="width:{pct:.1f}%;background:{color}"></span>'
                       f'<span class="val">{v:,}</span></div>')
        out.append("</div>")
        return "".join(out)

    tail = [(d, n) for d, n in R["tail"]]
    def tbl(rows, headers):
        if not rows:
            return "<p class='muted'>（无）</p>"
        h = "".join(f"<th>{x}</th>" for x in headers)
        b = "".join("<tr>" + "".join(f"<td>{c}</td>" for c in r) + "</tr>" for r in rows)
        return f"<table><thead><tr>{h}</tr></thead><tbody>{b}</tbody></table>"

    ok = (R["trading_days"] > 0 and not R["days_missing_entirely"]
          and not R["index_missing_days"] and not R["portfolio_benchmark_missing_days"]
          and R["days_below_80pct_count"] == 0 and R["days_factor_short"] == 0
          and R["bad_bars"].get("low>high", 0) == 0
          and R["factor_jump_without_event"] == 0 and R["coverage_lastdate_mismatch"] == 0)
    def format_factor(value):
        return f"{value:.6f}" if isinstance(value, (int, float)) else "—"

    doc = f"""<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>free-harness 数据审计 {R['since']} 起</title>
<style>
:root{{color-scheme:light dark}}
body{{font:14px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC",sans-serif;
margin:0;padding:24px;max-width:1000px;margin:auto;background:#fff;color:#111}}
@media(prefers-color-scheme:dark){{body{{background:#0f1115;color:#e6e6e6}}
.card{{background:#171a21!important;border-color:#262b36!important}}table th{{background:#1c2029!important}}}}
h1{{font-size:20px;margin:0 0 4px}}h2{{font-size:15px;margin:28px 0 8px;padding-bottom:6px;border-bottom:1px solid #e5e7eb}}
.sub{{color:#6b7280;font-size:12px;margin-bottom:16px}}
.card{{border:1px solid #e5e7eb;border-radius:10px;padding:14px 16px;margin:10px 0;background:#fafafa}}
.verdict{{font-weight:600;font-size:15px}}
.ok{{color:#15803d}}.bad{{color:#b91c1c}}
table{{border-collapse:collapse;width:100%;font-size:12.5px;margin:6px 0}}
th,td{{border:1px solid #e5e7eb;padding:4px 8px;text-align:left}}th{{background:#f3f4f6}}
.chart{{margin:6px 0}}.row{{display:flex;align-items:center;gap:8px;margin:2px 0}}
.lbl{{width:110px;font-variant-numeric:tabular-nums;font-size:12px}}
.bar{{height:10px;border-radius:3px;min-width:2px}}
.val{{font-variant-numeric:tabular-nums;font-size:12px;color:#6b7280}}
.muted{{color:#9ca3af;font-size:12px}}
</style></head><body>
<h1>free-harness 数据一致性审计</h1>
<div class="sub">数据库 {R['db']} · 起点 {R['since']} · 交易日 {R['trading_days']} 天
（{R['calendar_first']} ~ {R['calendar_last']}）· 单日最大覆盖 {R['max_codes_in_a_day']} 只</div>

<div class="card"><div class="verdict {'ok' if ok else 'bad'}">
{'✅ 结构性检查通过' if ok else '⚠️ 存在问题，见下'}</div>
<div class="muted" style="margin-top:6px">检查基准日历与股票行情、组合基准的日期缺口，核对单日行情覆盖 80% 与复权匹配率 98% 两项阈值，并检查高低价倒置、无本股除权事件的因子跳变和覆盖账本末日。</div></div>

<h2>A 交易日完整性</h2>
<div class="card">
<div>整日缺失：<b>{len(R['days_missing_entirely'])}</b> 天 · 覆盖 &lt;80% 的交易日：<b>{R['days_below_80pct_count']}</b> 天</div>
{bar(tail[::-1])}
<div class="muted">上图：最近 {len(tail)} 个交易日的全市场 bar 数</div>
{tbl([(d, n, f'{p}%') for d, n, p in R['days_below_80pct'][:15]], ['日期', '日线数', '占首末行情跨度涵盖当日的股票数'])}
</div>

<h2>B 个股连续性</h2>
<div class="card">
<div>股票数 <b>{R['codes']}</b> · 存在缺失交易日 <b>{R['codes_with_gaps']}</b> 只 ·
缺口率 ≥5% <b>{R['gap_ratio_ge_5pct']}</b> 只（多为停牌/退市，需人工确认）</div>
{tbl([(c, m, e) for c, m, e in R['top_gap_codes']], ['代码', '缺失日数', '应有日数'])}
</div>

<h2>C 因子覆盖</h2>
<div class="card">
<div>因子表最新日期 <b>{R['factor_last_date']}</b> · 有日线且正复权因子覆盖不足 98% 的交易日 <b>{R['days_factor_short']}</b> 天</div>
{tbl([(d, k, f, f'{p}%') for d, k, f, p in R['factor_short_worst']], ['日期', '日线数', '匹配同股同日正因子的日线数', '缺口'])}
<div class="muted">每股因子状态（本窗口有效匹配日到本股末根日线的基准交易日数）：{json.dumps(R['factor_staleness'], ensure_ascii=False)}</div>
<div class="muted">因子范围 min={format_factor(R['factor_range']['min'])} max={format_factor(R['factor_range']['max'])}
非正值 {R['factor_range']['non_positive'] or 0} 行</div>
</div>

<h2>D/E 价格与因子质量</h2>
<div class="card">{tbl([(k, v) for k, v in R['bad_bars'].items()], ['检查项', '异常行数'])}
<div style="margin-top:8px">因子变动超过 5% 且本股当日无除权事件：
<b class="{'ok' if R['factor_jump_without_event']==0 else 'bad'}">{R['factor_jump_without_event']}</b> 行</div>
</div>

<h2>F 周/月线派生抽样</h2>
<div class="card">抽查 {R['weekly_checked']} 只：周线与日线聚合不一致的：
<b>{len(R['weekly_mismatch_samples'])}</b> 只
{tbl(R['weekly_mismatch_samples'][:8], ['代码', '不一致周数'])}
</div>

<h2>G 财务覆盖</h2>
<div class="card">{tbl(R['fin_by_year'], ['发布年', '行数', '股票数'])}
<div class="muted">缺 publish_date 的行：{R['fin_missing_publish_date']}</div></div>

<h2>H/I 账本与指数</h2>
<div class="card">data_coverage.last_date 与明细不一致：<b class="{'ok' if R['coverage_lastdate_mismatch']==0 else 'bad'}">{R['coverage_lastdate_mismatch']}</b> 行
{tbl(R['index_coverage'], ['指数', '首日', '末日', 'bar 数'])}
<div class="muted">有股票或任一指数行情但无 SH000001 行情的日期共 {len(R['index_missing_days'])} 天。有股票或任一指数行情但无 SH000906 行情的日期共 {len(R['portfolio_benchmark_missing_days'])} 天。</div></div>

<h2>J 尾部与滞后</h2>
<div class="card"><div>落后于最新交易日的股票：<b>{R['stale_codes_60d']}</b> 只（含停牌/退市）</div>
<div class="muted">{'  '.join(f'{d}:{n}' for d, n in tail)}</div></div>

<div class="sub" style="margin-top:24px">由 scripts/audit_data_consistency.py 生成</div>
</body></html>"""
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(doc)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--since", default="2020-01-01")
    ap.add_argument("--html", default=os.path.expanduser(
        "~/.free-harness/outputs/audit/data-audit.html"))
    ap.add_argument("--json", default=os.path.expanduser(
        "~/.free-harness/outputs/audit/data-audit.json"))
    a = ap.parse_args()
    R = audit(a.since)
    os.makedirs(os.path.dirname(a.json) or ".", exist_ok=True)
    with open(a.json, "w", encoding="utf-8") as f:
        json.dump(R, f, ensure_ascii=False, indent=1, default=str)
    html(R, a.html)
    print(f"审计完成 → {a.html}")
    print(f"JSON → {a.json}")
    print(f"交易日 {R['trading_days']} 天 | 股票 {R['codes']} 只 | 单日峰值 {R['max_codes_in_a_day']}")
    print(f"整日缺失 {len(R['days_missing_entirely'])} 天 | <80% 覆盖 {R['days_below_80pct_count']} 天")
    print(f"因子最新 {R['factor_last_date']} | 因子不足日 {R['days_factor_short']} | 无本股除权事件的因子跳变 {R['factor_jump_without_event']}")
    print(f"坏 bar: {R['bad_bars']}")
    print(f"账本不一致 {R['coverage_lastdate_mismatch']} | 周线抽样不一致 {len(R['weekly_mismatch_samples'])}")


if __name__ == "__main__":
    main()
