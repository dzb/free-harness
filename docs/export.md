# 数据导出

`/settings → 数据导出` 提供四类用户数据下载；对话页会话菜单也提供 Markdown/JSON 导出。
所有导出端点返回附件（`Content-Disposition: attachment`），不进入聊天/LLM 上下文。

## 导出类型

| 类型 | 端点 | 格式 | 内容 |
|---|---|---|---|
| 对话 | `GET /api/export/chat` | `md` / `json` | 当前/指定会话完整消息；JSON 含 blocks（工具调用/结果/附件名），Markdown 含工具轨迹行 |
| 诊断历史 | `GET /api/export/diagnosis` | `csv` / `json` | 指定 code 的诊断账本；默认正式口径（排除 pm-loop），`scope=all` 含快速 |
| 持仓/成交 | `GET /api/export/portfolio` | `csv` / `json` | 账户现金、持仓、最近 500 条成交 |
| 回测 | `GET /api/export/backtest` | `json` / `csv` | 最近一份回测结果；CSV 为逐日 records |

查询参数：

```http
GET /api/export/chat?sessionId=sess_x&userId=local&accountId=default&format=md
GET /api/export/diagnosis?code=600519&style=value&limit=50&scope=formal&format=csv
GET /api/export/portfolio?account=default&format=csv
GET /api/export/backtest?format=csv
```

## 鉴权与归属

- 全部走 `AdminAuth.require`：loopback 直接可用；非 loopback 需要
  `HARNESS_ADMIN_TOKEN`（`Authorization: Bearer ...`）；
- 对话导出校验 `sessionOwner` 与 `accountId`，不能跨用户/账户导出；
- 持仓导出校验账户存在；诊断/回测是全局研究数据，不按账户隔离；
- 文件名固定 ASCII（如 `chat-sess_x.md`、`portfolio-default.csv`）。

## CSV 约定

- UTF-8 + BOM，Excel 直接打开中文不乱码；
- RFC4180 引号/逗号/换行转义；
- 防公式注入：单元格以 `= + - @` 开头时前置 `'`；
- 诊断 CSV 列取本次记录字段并集（不同版本账本字段可能不同）；
- 组合 CSV 用 `type` 列区分 `holding` / `trade`；
- 回测 CSV 只导 `records` 逐日记录，指标/归因在 JSON 里。

## UI

- `/settings` 新增「数据导出」Tab：对话、诊断、组合、回测/报告四张卡；
- 对话页 `··· → 导出 Markdown / 导出 JSON` 调同一服务端端点（不再只导当前前端可见文本）；
- 下载失败展示后端错误（如会话不属于当前账户、没有回测结果）。

## 边界

- 不是全量备份：不包含 config/密钥、数据库文件、memory shards、附件二进制；
- 回测只导**最近一份**；历史 run 仍走 `/api/backtest/latest`/结果目录；
- 诊断按单只 code 导出，不支持全市场一次导出；
- 导出内容含研究结论与组合数据，按敏感数据处理；服务端不额外加密；
- 不提供压缩包/分页下载；超大会话按现有 100 条消息上限导出。

## 测试

- `AgentAppSmokeTest`：对话/诊断/组合导出 200 + 附件头 + CSV 头；
- `SettingsView.spec.ts`：数据导出 Tab 四类卡片渲染；
- 既有 `ChatPanel` 编译/测试覆盖导出菜单改动。
