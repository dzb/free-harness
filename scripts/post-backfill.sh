#!/usr/bin/env bash
# 回补完成后的收尾: 删旧评分缓存 → 四策略回归 → 摘要
# 用法: ./scripts/post-backfill.sh [START_DATE] [END_DATE]
set -euo pipefail

START="${1:-2025-01-01}"
END="${2:-$(date +%F)}"
TMP="${TMPDIR:-/tmp}"
OUT="$TMP/free-harness/post-backfill"
PORT_FILE=""
for d in "${HARNESS_RUNTIME_DIR:-}" "${XDG_RUNTIME_DIR:+$XDG_RUNTIME_DIR/free-harness}" "$HOME/.free-harness/runtime" "${XDG_DATA_HOME:-$HOME/.local/share}/free-harness/runtime"; do
  [ -n "$d" ] && [ -f "$d/http.port" ] && { PORT_FILE="$d/http.port"; break; }
done
PORT="$(cat "${PORT_FILE:-/nonexistent}" 2>/dev/null || true)"
API="http://localhost:${PORT:-8080}"

echo "── 1. 确认回补完成 ──"
status=$(curl -s "$API/api/data/backfill/progress" | python3 -c "
import json,sys; d=json.load(sys.stdin); print(d.get('status','?'))")
if [ "$status" = "running" ]; then
    echo "回补仍在运行, 先等它完成或手动停止 (DELETE $API/api/data/backfill)"; exit 1
fi
echo "回补状态: $status ✓"

# 步骤 2（清理 value_v6 评分缓存）已删——Java ScoringSignalProvider.cleanupStaleScoreCaches() 每日接管

echo "── 3. 四策略回归 $START → $END ──"
mkdir -p "$OUT"
for s in value garp momentum aigu; do
    printf "%-9s " "$s"
    curl -s -X POST "$API/api/backtest/run?strategy=$s&start=$START&end=$END" \
        -o "$OUT/$s.json" -w 'HTTP:%{http_code} ' --max-time 3600
    JSON="$OUT/$s.json" python3 -c "
import json, os
d=json.load(open(os.environ['JSON'])); m=d['metrics']
print(f\"ret={m['totalReturn']*100:+.2f}% sharpe={m['sharpe']} maxDD={m['maxDrawdown']*100:.1f}% trades={m['totalTrades']}\")"
done
echo "── 完成。对比基线: value +15.06 / garp -4.24 / momentum -27.62 / aigu +73.33 ──"
