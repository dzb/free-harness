#!/usr/bin/env bash
#
# sync-adjustment-factors.sh — 同花顺官方复权因子 dump → corporate_events（权威事件层）
#
# 说明（见 docs/data-layer-v3.md）：
#   官方 adjustment-factors Parquet dump 提供全市场「每股口径除权事件」（含配股），
#   作为权威事件源写入 corporate_events（source=hithink-dump），供除权检测/审计/观测。
#   ⚠️ 本脚本只建事件层、不重建因子 —— 因子口径维持 腾讯 qfq/raw 比值逐日全密度。
#
# 依赖：curl、python3、duckdb CLI（https://duckdb.org，读 parquet）
# 用法：./scripts/sync-adjustment-factors.sh [duckdb路径] [后端地址]
set -euo pipefail

TMP="${TMPDIR:-/tmp}"
DUCKDB="${1:-$TMP/duckdb}"
PORT_FILE=""
for d in "${HARNESS_RUNTIME_DIR:-}" "${XDG_RUNTIME_DIR:+$XDG_RUNTIME_DIR/free-harness}" "$HOME/.free-harness/runtime" "${XDG_DATA_HOME:-$HOME/.local/share}/free-harness/runtime"; do
  [ -n "$d" ] && [ -f "$d/http.port" ] && { PORT_FILE="$d/http.port"; break; }
done
PORT="$(cat "${PORT_FILE:-/nonexistent}" 2>/dev/null || true)"
API="${2:-http://127.0.0.1:${PORT:-8080}}"
CONFIG="${HARNESS_CONFIG_DIR:-}"
if [ -z "$CONFIG" ]; then
  if [ -d "$HOME/.free-harness" ]; then CONFIG="$HOME/.free-harness"; else CONFIG="${XDG_CONFIG_HOME:-$HOME/.config}/free-harness"; fi
fi
CONFIG="$CONFIG/config.json"
WORK="$TMP/adjfactors"

# 1) API key（不回显）
KEY=$(python3 -c "import json;print(json.load(open('${CONFIG}')).get('hithink',{}).get('apiKey',''))")
if [ -z "$KEY" ]; then echo "缺少 hithink.apiKey"; exit 2; fi

mkdir -p "$WORK"

# 2) 拿预签名下载 URL
URL=$(curl -s -m 30 "https://fuyao.aicubes.cn/api/dump/market-dumps/adjustment-factors/download-url" \
      -H @<(printf 'X-api-key: %s' "$KEY") | python3 -c "import json,sys;print(json.load(sys.stdin)['data']['presigned_url'])")
echo "dump: $(basename "$URL")"

# 3) 下载 parquet
curl -s -m 600 "$URL" -o "$WORK/adj.parquet"
ls -la "$WORK/adj.parquet"

# 4) parquet → JSON（ex_date_ms 毫秒 → 北京时间日期；每股口径）
"$DUCKDB" -csv -noheader -c "
COPY (SELECT ticker AS code,
             strftime(to_timestamp(ex_date_ms/1000) AT TIME ZONE 'Asia/Shanghai', '%Y-%m-%d') AS exDate,
             dividend_per_share, per_share_bonus, allotment_ratio, allotment_price
      FROM '$WORK/adj.parquet') TO '$WORK/events.csv' (FORMAT csv, HEADER false)"
python3 - "$WORK/events.csv" "$WORK/events.json" <<'EOF'
import csv, json, sys
src, dst = sys.argv[1], sys.argv[2]
rows=[]
with open(src) as f:
    for r in csv.reader(f):
        if len(r) < 6: continue
        code, ex, div, bonus, allo, price = r
        if not code or not ex: continue
        def num(x):
            try: return float(x)
            except Exception: return 0.0
        rows.append({"code": code, "exDate": ex,
                     "dividendPerShare": num(div), "perShareBonus": num(bonus),
                     "allotmentRatio": num(allo), "allotmentPrice": num(price)})
json.dump({"source": "hithink-dump", "events": rows}, open(dst, "w"))
print("events:", len(rows))
EOF

# 5) 导入 corporate_events（幂等，覆盖同 code+exDate）
curl -s -m 300 -X POST "$API/api/data/events/import" \
     -H "Content-Type: application/json" --data-binary @"$WORK/events.json" | python3 -m json.tool
echo "sync done"
