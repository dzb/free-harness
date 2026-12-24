# 工具权限规则（permissions.json）

用户级规则文件：`<dataRoot>/permissions.json`（`HARNESS_DATA_DIR` 可重定向）。
文件不存在 = 无用户规则。文件变更由 `WatchService` 热重载；解析失败保持旧规则。

规则只影响**工具审批判定**，不改变工具实现。完整审批流程见
[`docs/approval-v2.md`](approval-v2.md)。

## 1. 基本格式

```json
{
  "rules": [
    {
      "name": "禁删账号",
      "tool": "delete_account",
      "behavior": "DENY",
      "priority": 50,
      "reason": "账号删除需走 Web 界面二次确认"
    }
  ]
}
```

| 字段 | 必填 | 说明 |
|---|---|---|
| `name` | ✅ | 规则名（命中时进日志/审批理由） |
| `tool` | ✅ | 工具名；精确匹配，或前缀通配 `web_*` |
| `behavior` | ✅ | `ALLOW` / `DENY` / `ASK` |
| `priority` | ❌ | 默认 50；**必须 < 100**（≥100 为框架内置防御段，用户规则不可侵入） |
| `reason` | ❌ | 命中说明，默认用 `name` |

判定顺序：`priority` 大者优先；同 priority 下内置段按 `DENY > ASK > ALLOW` 收敛；
用户规则段按 priority 降序**第一条命中即返回**。

## 2. 参数级规则（只收紧）

可选 `field` + `pattern` 把规则限定到**顶层参数**：

```json
{
  "rules": [
    {
      "name": "禁止抓取恶意域名",
      "tool": "web_fetch",
      "behavior": "DENY",
      "priority": 80,
      "field": "url",
      "pattern": "https://*.evil.example/*",
      "reason": "域名黑名单"
    },
    {
      "name": "全市场回填需确认",
      "tool": "backfill_data",
      "behavior": "ASK",
      "priority": 70,
      "field": "all",
      "pattern": "true",
      "reason": "全市场回填是重资源操作"
    }
  ]
}
```

规则：

- `field` 必须是**顶层参数键**，字符集 `[A-Za-z0-9_-]{1,64}`；不支持嵌套路径。
- `pattern` 是 glob：`*` 任意长度、`?` 单字符，其余字符**按字面量、区分大小写**。
  例：`https://*.evil.example/*`、`600519`、`true`。
- `field` 与 `pattern` 必须同时出现；缺失时该条跳过并告警。
- **参数级只允许 `DENY` / `ASK`。** 参数级 `ALLOW` 会被拒绝并告警——配置面不能
  通过这些规则放宽权限；要放行请删除规则或使用工具级规则（并自行承担风险）。
- `field` 不存在或值为 `null` → 不命中（不会因为缺参而误杀）。
- 显式 `DENY`/`ASK` 优先于 `auto` 模式、owner 自动放行与「总是允许」记忆；
  这是有意的：用户写进配置的限制不能被运行时便利覆盖。

## 3. 示例

**只允许本地回环的 web_fetch？** 不建议用 ALLOW 白名单（参数级 ALLOW 被拒绝）；
用 DENY 黑名单（公网域名无法穷举，白名单应通过代码/工具本身实现）：

```json
{"rules":[
  {"name":"禁内网地址","tool":"web_fetch","behavior":"DENY","priority":90,
   "field":"url","pattern":"http://127.0.0.1/*","reason":"禁止访问本机"}
]}
```

**自选股写入全免确认（工具级 ALLOW，风险自担）：**

```json
{"rules":[
  {"name":"允许自选写入","tool":"watchlist_*","behavior":"ALLOW","priority":60}
]}
```

**让所有 MCP 调用必须确认：**

```json
{"rules":[
  {"name":"MCP 需确认","tool":"mcp_*","behavior":"ASK","priority":70,"reason":"外部工具"}
]}
```

## 4. 观测

- 命中 DENY：工具结果返回「工具调用被拒绝（规则名）: 原因」，不执行。
- 命中 ASK：进入审批流；可挂起会话返回审批卡。不可挂起循环的模型工具面会剔除 preflight=ASK 的工具（显式用户 ALLOW 例外），残余 ASK 返回「待人工审批」文本。
- 热重载：保存文件后下一次工具调用即生效；解析失败保持旧规则并打 WARN。
- `/api/tools` 暴露工具 `readOnly/alwaysAsk`；规则本身不提供 HTTP 编辑接口，
  直接编辑 `permissions.json`。

## 5. 测试

- `PermissionGlobTest`：`*`/`?`、字面量、大小写、正则元字符转义。
- `PermissionRuleStoreTest`：工具级兼容、参数 DENY/ASK、字段缺失不命中、
  参数级 ALLOW 被拒绝、非法 field/priority 跳过、热加载计数。

## 6. 边界

- 参数级规则只看一个顶层字段；需要多字段联合约束时写多条规则或落到代码层。
- 文件名/路径 glob 区分大小写；URL 主机名大小写差异需自行列全或改用代码策略。
- 规则是**审批层**限制，不替代工具内部的参数校验/SSRF/数据口径保护。
