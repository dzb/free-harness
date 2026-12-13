# 出口策略（D2d-1）

对**不可信出口**（web_fetch / 远程 MCP）增加可选 allowlist；默认 `public` 保持现状。
**不替代** `SsrfGuard`：allowlist 先于 DNS/SSRF 判定；public 模式再走 SSRF 解析/拦截。

## 配置

| 键 | 默认 | 说明 |
|---|---|---|
| `network.egress.mode` | `public` | `public`（放行）或 `allowlist` |
| `network.egress.allow` | 空 | 逗号分隔 host；支持精确 host 与 `*.domain`（匹配子域、不含 apex） |

- 大小写不敏感；`public` 模式不做 host 限制。
- 非法 URL、非 http(s)、带 userinfo → 一律拒绝（`invalid_url`）。
- allowlist 未命中 → `not_allowlisted`（`EgressException`）。

## 接线

- `WebFetchService`：可选 `EgressPolicy` 构造（旧 3 参默认 public）；先检查 `WEB_FETCH`
  再做 `SsrfGuard.resolvePublic`，确保白名单拒绝不触发 DNS；随后才进 DeepSeek/本地直连；
  `WebToolsService` 捕获后返回
  `URL 被拒绝: ...`。不跟随重定向、5MB/50k 字符上限等行为不变。
- `McpClientProvider`：`(McpServerConfig, EgressPolicy)` 构造（旧构造 public）；远程 MCP
  先检查 `MCP_REMOTE`，再做 SSRF 解析，拒绝抛 `IllegalArgumentException`（明确原因）。
- `WebToolsService`/`McpToolsService` 注入 EgressPolicy，保留旧测试构造重载。
- 可信行情数据源（`HttpClientFacade` 直连）不受影响。

## 边界

- 只做 host 白名单，不是网络沙箱；IP 直连仍由 SsrfGuard 判公网。
- `*.domain` 不匹配裸域，需要时同时列出 `domain` 与 `*.domain`。
- 拒绝发生在任何网络请求之前（web/MCP 均如此）。
