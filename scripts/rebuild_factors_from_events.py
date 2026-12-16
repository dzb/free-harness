#!/usr/bin/env python3
"""按事件法重建指定股票的复权因子（缺口内有除权事件的那批）。

用法：python3 scripts/rebuild_factors_from_events.py [codes.json]
  codes.json = ["600519", ...]（缺省 <系统临时目录>/A_codes.json）


调用路径与应用内一致（`POST /api/data/factors/{code}`：upsert 事件 + syncFromEvents），
并记录重建前后在固定采样日的因子变化，供判断"历史是否被改写"。
"""
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import time
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parent))
from harness_layout import market_db, port_file_candidates, outputs_dir  # noqa: E402


def _audit_path():
    out = outputs_dir() / 'audit' / 'factor-rebuild.json'
    out.parent.mkdir(parents=True, exist_ok=True)
    return out

PORT = ''
for candidate in port_file_candidates():
    try:
        PORT = candidate.read_text().strip()
        if PORT:
            break
    except OSError:
        continue
if not PORT:
    print('http.port 不存在（已检查 HARNESS_RUNTIME_DIR/XDG/legacy）— 先启动应用', file=sys.stderr)
    sys.exit(1)
DB = str(market_db())
SAMPLES = ('2022-01-04', '2024-01-02', '2026-09-04')

codes_path = (sys.argv[1] if len(sys.argv) > 1
              else str(Path(tempfile.gettempdir()) / 'A_codes.json'))
codes = json.load(open(codes_path))
conn = sqlite3.connect(DB, timeout=300)
cur = conn.cursor()


def factors_at(code):
    q = ",".join("?" * len(SAMPLES))
    cur.execute(f"SELECT trade_date, factor FROM factor_daily WHERE market='CN' AND code=? "
                f"AND trade_date IN ({q})", (code, *SAMPLES))
    return dict(cur.fetchall())


stats = {'ok': 0, 'no_events': 0, 'fail': 0, 'drift_gt5': 0}
drifts = []
worst = []
t0 = time.time()
for i, code in enumerate(codes, 1):
    before = factors_at(code)
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/api/data/factors/{code}", timeout=60) as r:
            data = json.load(r)
        events = data.get('events') or []
        if not events:
            stats['no_events'] += 1
            continue
        body = json.dumps(events).encode()
        req = urllib.request.Request(f"http://127.0.0.1:{PORT}/api/data/factors/{code}",
                                     data=body, headers={'Content-Type': 'application/json'})
        with urllib.request.urlopen(req, timeout=120) as r:
            json.load(r)
        stats['ok'] += 1
    except Exception as e:
        stats['fail'] += 1
        print(f"  FAIL {code}: {type(e).__name__} {e}", flush=True)
        continue

    after = factors_at(code)
    d = max((abs(after[k] / before[k] - 1) for k in SAMPLES
             if k in before and k in after and before[k]), default=0.0)
    if d:
        drifts.append(d)
        if d > 0.05:
            stats['drift_gt5'] += 1
            worst.append((code, round(d * 100, 1),
                          {k: (round(before[k], 4), round(after.get(k, 0), 4)) for k in SAMPLES if k in before}))
    if i % 50 == 0:
        el = time.time() - t0
        print(f"  进度 {i}/{len(codes)} | 重建 {stats['ok']} 失败 {stats['fail']} | {el/60:.0f}min "
              f"ETA {el/i*(len(codes)-i)/60:.0f}min", flush=True)

drifts.sort()
print(f"\n完成: {stats} | 采样日因子漂移 中位 {drifts[len(drifts)//2]*100:.2f}% "
      f"最大 {drifts[-1]*100:.2f}%" if drifts else "无漂移")
for w in sorted(worst, key=lambda x: -x[1])[:10]:
    print("  改写>5%:", w)
json.dump({'stats': stats, 'drift_median': drifts[len(drifts)//2] if drifts else 0,
           'drift_max': drifts[-1] if drifts else 0,
           'worst': sorted(worst, key=lambda x: -x[1])[:50]},
          open(_audit_path(), 'w'), ensure_ascii=False)
