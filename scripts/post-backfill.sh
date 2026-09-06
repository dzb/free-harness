#!/usr/bin/env bash
# 回补完成后的收尾: 删旧评分缓存 → 四策略回归 → 摘要
# 用法: ./scripts/post-backfill.sh [START_DATE] [END_DATE]
set -euo pipefail

START="${1:-2025-01-01}"
END="${2:-2026-08-22}"
API="http://localhost:$(cat ~/.free-harness/runtime/http.port 2>/dev/null || echo 8080)"

echo "── 1. 确认回补完成 ──"
status=$(curl -s "$API/api/data/backfill/progress" | python3 -c "
import json,sys; d=json.load(sys.stdin); print(d.get('status','?'))")
if [ "$status" = "running" ]; then
    echo "回补仍在运行, 先等它完成或手动停止 (DELETE $API/api/data/backfill)"; exit 1
fi
echo "回补状态: $status ✓"

echo "── 2. 清理残缺历史算出的评分缓存 ──"
n=$(ls ~/.free-harness/outputs/score-cache/value_v6_*.jsonl 2>/dev/null | wc -l)
rm -f ~/.free-harness/outputs/score-cache/value_v6_*.jsonl
echo "已删 value v6 缓存 ${n} 份(将按全深度历史重算)"

echo "── 3. 四策略回归 $START → $END ──"
mkdir -p /tmp/opencode/post-backfill
for s in value garp momentum aigu; do
    printf "%-9s " "$s"
    curl -s -X POST "$API/api/backtest/run?strategy=$s&start=$START&end=$END" \
        -o "/tmp/opencode/post-backfill/$s.json" -w 'HTTP:%{http_code} ' --max-time 3600
    python3 -c "
import json
d=json.load(open('/tmp/opencode/post-backfill/$s.json')); m=d['metrics']
print(f\"ret={m['totalReturn']*100:+.2f}% sharpe={m['sharpe']} maxDD={m['maxDrawdown']*100:.1f}% trades={m['totalTrades']}\")"
done
echo "── 完成。对比基线: value +15.06 / garp -4.24 / momentum -27.62 / aigu +73.33 ──"
