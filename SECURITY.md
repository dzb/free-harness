# Security Policy

## Supported versions

当前维护版本为 **0.1.x**。安全修复只保证进入最新 `0.1.x`；更早版本请先升级。

## Threat model

Free-Harness 是**单用户、本地优先**的 A 股分析/回测工具，不是多租户 SaaS：

- HTTP 默认只绑定 `127.0.0.1`；非 loopback 部署必须在反向代理层做认证/隔离。
- 配置了 `HARNESS_ADMIN_TOKEN` 后，非 loopback 来源访问 `/api/admin/**`、MCP 管理端点
  以及整组 `/api/chat/**`（对话/审批/会话写入）必须带 `Authorization: Bearer <token>`；
  loopback 来源免 token（本机 Web UI）。审批端点的 `userId` 是归属标签，不是认证凭证。
- 对 `/api/**` 请求（含会执行 agent/诊断的 GET）有 Origin/Referer/Sec-Fetch-Site 同源校验；
  无浏览器头的 curl/TUI 放行。web_fetch 与远程 MCP 传输固定 DNS 解析结果，避免 rebinding。
- HITL 审批：工具审批卡、记忆写入审批；`ChatHitlStore.take` 原子消费，同一 `toolCallId` 只能恢复一次；
  审批必须绑定发起会话 `sessionId`。
- LLM key、Webhook、同花顺 key 只从环境变量或 `DataLayout` 配置目录（固定 `~/.free-harness/`）读取
  （`config.toml` 优先 / `config.json`），不写入代码/日志；
  配置文件原子写并尽量限制为当前用户可读。
- 本地数据（账户/持仓/成交、诊断历史、对话、长期记忆）是敏感数据；布局见
  `STORAGE.md`（用户级固定 `~/.free-harness/`；市场类数据在 DATA_DIR），
  请自行保护 OS 账户与备份。

**明确不在范围内**：公网直接暴露、多用户共享、不可信插件/工具、在不受信任的机器上运行。
反向代理把远程流量以 loopback 转发时，本程序会按本机流量对待——这种部署必须在代理层鉴权。

## Reporting a vulnerability

请不要公开提交 issue。优先使用仓库的 **GitHub Security Advisory**（Security → Report a
vulnerability），或私下联系维护者。请提供：

- 影响版本/commit
- 复现步骤与最小 PoC
- 影响面（本地/远程、是否需要登录、是否泄露数据）
- 建议修复方向（如有）

我们会在确认后给出修复/披露计划；在修复发布前请勿公开细节。

## Operational hardening

- 不要把 `HARNESS_ADMIN_TOKEN`、LLM key、券商/数据源 key 提交到仓库。
- 不要在公网监听 `freeway.http.server.host=0.0.0.0`；如必须，前置 TLS + 认证代理。
- 备份数据目录时按敏感数据对待；`market.db` 之外的 `accounts/`、`sessions/`、
  `diagnosis/` 尤其敏感。用户级目录固定 `~/.free-harness`（市场类数据在 DATA_DIR，默认 `<APP_DIR>/data` 或 `HARNESS_DATA_DIR`）。
- 只安装可信的 MCP server/策略插件；插件是启动期可信扩展，拥有进程权限。
- 发现数据目录权限异常时，先停止服务再修权限，不要用 `chmod 777`。

## License

本仓库当前**没有 LICENSE 文件**，默认保留所有权利（All rights reserved）。未获得明确书面许可，
不得复制、修改、分发或用于商业用途。若未来需要开源/对外授权，再单独添加 LICENSE。

## Dependency / supply chain

- 第三方依赖由 jeno 按锁定坐标解析；升级依赖走正常 PR + CI。
- MCP 外部工具可能执行本机命令；启用前确认 server 来源与权限。
