# 设置页

`/settings` 是日常配置面，不承担首启门（首启准备仍在 `/setup`）。五个 Tab：

| Tab | 内容 | 落点 |
|---|---|---|
| 模型与联网 | LLM 供应商/网关/Key/Fast-Deep 模型；联网开关/搜索 Key/后端链/权威站点 | `POST /api/setup/llm`、`POST /api/settings/web`（热生效 + 写 config 文件） |
| 对话与界面 | 默认诊股模式、新建账户默认投资风格；TUI 工具轨迹展开 | localStorage（前两项）/ `POST /api/settings/tui`（TUI） |
| 账户管理 | 账户列表/新建/删除；切换当前账户 | `/api/accounts` |
| 数据导出 | 对话 Markdown/JSON、诊断历史 CSV/JSON、组合 CSV/JSON、最近回测；见 [export.md](export.md) |
| 系统 | 版本/commit/构建时间/Java/工作区；healthz；MCP server；调试链接 | `/api/runtime/build-info`、`/healthz`、`/api/tools/mcp/status` |

## 模型与联网

- 供应商列表来自 `/api/setup/providers`（OpenAI Chat Completions 兼容端点）；
- 保存后立即热生效；服务端同时写当前生效的 `config.toml`/`config.json`（权限 600）；
- 保存后会调 `/api/setup/test` 做一次真实 LLM 校验，失败会展示原因而不是留到聊天里；
- 模型可点「探测模型」走 `POST /api/setup/models`；探测失败允许手填；
- 搜索配置支持 deepseek / ddg 后端链、权威站点白名单；搜索测试会产生 1 次计费；
- Key 只回显脱敏值，留空保存 = 保留现值；本地 Ollama 可留空（provider `keyOptional`）。

## 对话与界面

- 外观/默认诊股模式/投资风格是**浏览器本地偏好**（localStorage），不写服务端；
  主题细节见 [themes.md](themes.md)，快捷键见 [keyboard-shortcuts.md](keyboard-shortcuts.md)；
- TUI「工具轨迹默认展开」走 `/api/settings/tui`，仅影响 `free.sh` 终端客户端；
- 账户风格是服务端账户属性，在本页账户管理里新建时选择。

## 数据导出

- 下载当前会话、诊断账本、组合持仓/成交、最近回测结果；端点与格式见 [export.md](export.md)；
- 对话页会话菜单的「导出 Markdown/JSON」走同一 `/api/export/chat`。

## 账户

- 新建账户需要名称 + 投资风格；
- 删除有持仓的账户会被后端 409 拒绝；
- 账户切换与自选/持仓隔离沿用既有 `accountStore`。

## 系统

- 构建信息来自 `/api/runtime/build-info`（version/commit/branch/builtAt/dirty/javaVersion）；
- 健康检查用 `/healthz`（轻量，不触发 news 网络请求）；
- MCP 状态来自 `/api/tools/mcp/status`；配置增删仍在 Agent/MCP 管理面；
- 调试链接：`/api/routes`、`/api/tools`、`/api/metrics`、`/api/data/stats`（只读，按需打开）。

## 鉴权与安全

- `/api/setup/llm`、`/api/settings/web`、`/api/settings/tui` 写端点走 `AdminAuth.requireStrict`：
  loopback 可直接用；非 loopback 需 `HARNESS_ADMIN_TOKEN`；
- Key 不进入前端日志、不回显；保存请求只发送新值/留空保留；
- 配置文件权限 600；页面不展示完整 key。

## 与 `/setup` 的关系

- `/setup` 是首启门 + 数据准备向导（LLM、自选、快速采集）；
- `/settings` 是日常配置，随时可进；两者写同一组后端配置端点，保存即热生效；
- 数据准备进度/自选采集仍只在 `/setup`。

## 测试

- `SettingsView.spec.ts`：五个 Tab 渲染；外观切换写 `fh-theme`；数据导出 Tab 四类卡片；
  系统 Tab 展示版本/commit/健康；保存模型 Key 调用 `/api/setup/llm` 并显示成功消息。
- `SetupView.spec.ts` 继续覆盖首启准备页；后端 setup handler 测试不变。
