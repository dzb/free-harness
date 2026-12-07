# screen_strategy：动量与 AIGU 策略筛选

`screen_strategy` 读取最近一次批量评分文件，筛 `momentum` 或 `aigu` 候选。

## 自动处理评分滞后

- 不传 `date` 时，自动选择**最近一个实际存在评分文件的日期**，跳过空日期/失败批次。
- 显式传 `date` 但没有该日评分时，直接报错并给出最近可用日期，不静默改用其它日期。
- 返回 `asOf` 与 `staleDays`；`staleDays > 1` 时输出「评分滞后」警告。
- 警告不会丢弃候选，但明确说明候选来自历史评分，并提示先确认 `batch_score` 是否运行。

## 参数

```json
{
  "strategy": "momentum | aigu",
  "minScore": 60,
  "minCoverage": 0.7,
  "date": "2026-12-06",
  "limit": 10
}
```

## 输出

```text
策略筛选 strategy=momentum 评分日期=2026-12-06 staleDays=1：
688489 三未信安 score=72.1 coverage=69.4% missing=[PE, PS, ...]
source=batch_score asOf=2026-12-06
```

## AIGU 二次确认

`aiguScore` 只是候选排序，不是触发结论。筛选后必须对候选调用：

```json
{"tool":"aigu_diagnose","args":{"code":"000158"}}
```

`aigu_diagnose` 会返回触发/否决/黄牌/观察项。例如 000158 可能得到
"AIGU score 76.5，但诊断结论为回避（空头逆击/加速赶顶）"。

Agent 调用示例：

```text
用户：帮我找动量强势股
→ screen_strategy(strategy=momentum, minScore=65, limit=10)

用户：找 AIGU 候选并确认
→ screen_strategy(strategy=aigu, minScore=70, limit=10)
→ 对前 N 只调用 aigu_diagnose
```
