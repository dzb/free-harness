# free-agent 配置说明

> 本文档由源码核对生成(`@Value`/`@Symbol` 注解、`config-default.json`、CLI 与框架 HttpModule)。
> 配置架构见文末「配置提供机制」。

## 快速开始

**零配置即可启动**——不设任何项也能起服务;只是 LLM 相关功能(诊断/聊天)会被禁用。

唯一「实质必需」项是一把 LLM key。最小可用启动:

```bash
export DEEPSEEK_API_KEY=sk-xxxx      # 或 LLM_API_KEY，二选一
mvn -pl free-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp
```

启动 banner 打印 `LLM: enabled` 即表示 key 已被识别。其余配置项均有默认值,按需覆盖。

---

## 配置项清单

### 1. LLM(诊断 / 聊天核心)

| 配置项 | 作用 | 默认 | 必需性 |
|---|---|---|---|
| `LLM_API_KEY` | LLM API key | 空 | **诊断/聊天必需**(否则 `LLM: disabled`,chat 返回 503) |
| `DEEPSEEK_API_KEY` | `LLM_API_KEY` 的回退别名 | 空 | 与上者二选一 |
| `LLM_BASE_URL` | LLM 网关地址 | `https://api.deepseek.com/v1` | 可选 |
| `LLM_FAST_MODEL` | 分析师用快模型 | `deepseek-v4-flash` | 可选 |
| `LLM_DEEP_MODEL` | manager/plan/PM 用深模型 | `deepseek-v4-pro` | 可选 |
| `LLM_BACKUP_URL` | 故障转移网关 | 空 | 可选 |

### 2. 诊断行为(全可选,有默认)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `DIAGNOSIS_DEBATE_ROUNDS` | 多空辩论轮数 | `3` |
| `DIAGNOSIS_RISK_ROUNDS` | 风险辩论轮数 | `2` |
| `DIAGNOSIS_DEBATE_COMPRESS` | 辩论压缩开关(也可写 config.json 嵌套 `diagnosis.debateCompress`) | `false` |
| `MEMORY_MAX_ENTRIES` | 记忆最大条目数 | `50` |
| `AGENT_INVEST_STYLE` | 默认投资风格:`value` / `garp` / `momentum` / `quant` | `value` |

### 3. 可选增强 / 通知

| 配置项 | 作用 | 默认 |
|---|---|---|
| `HITHINK_FINANCE_API_KEY` | 同花顺金融数据服务 Key(缺省则 hithink 源禁用,诊断自动回退东财) | 空 |
| `NOTIFY_WEBHOOK_URL` | 企业微信机器人通知 URL | 空 |
| `hithink.apiKey` | 同上,config.json 内嵌写法 | 空 |
| `ratelimit.hithinkMinIntervalMs` | hithink 最小请求间隔(官方配额对突发敏感,默认偏保守) | `2000` |
| `ratelimit.hithinkMaxJitterMs` | hithink 抖动上限 | `300` |

### 4. HTTP 服务(框架,可选)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `freeway.http.server.port` | 监听端口 | `8080` |
| `freeway.http.server.host` | 监听地址 | `127.0.0.1` |

> 兼容旧前缀 `freeway.web.server.port`。

### 4.1 数据层 HTTP 传输(HttpGateway,可选)

数据抓取客户端共享一个单例 `HttpGateway`(`DefaultHttpGateway`),连接超时与重试统一配置:

| 配置项 | 作用 | 默认 |
|---|---|---|
| `http.connectTimeoutSec` | 共享 HttpClient 连接超时(秒) | `10` |
| `http.maxAttempts` | 每次请求最多尝试次数(1=不重试) | `2` |
| `http.retryBackoffMs` | 重试间隔(毫秒,仅对传输失败重试) | `500` |

> per-call 的**读超时**挂在各请求的 `HttpRequest.timeout(...)` 上,不由此处控制。`LlmClient`(analyst)与 CLI 自带独立 HttpClient,不走此网关。

### 5. 日志

**机制**:SLF4J → **JUL(java.util.logging)**(非 Logback)。基础配置在 `free-agent-app/src/main/resources/logging.properties`,由框架 `JULEnhancer` 在启动早期加载(装 `JULConsoleFormatter`,并按需加文件 Handler)。SLF4J→JUL 级别映射:`TRACE→FINEST`、`DEBUG→FINE`、`INFO→INFO`、`WARN→WARNING`、`ERROR→SEVERE`。

**默认级别**(`logging.properties`,按包):

| Logger | 级别 |
|---|---|
| 根 `.level` | `INFO` |
| `com.jujin.freeway`(框架) | `WARNING` |
| `com.jujin.agent`(含 data/analysis/backtest…) | `INFO` |

**改级别**:JUL 不认 `-Dlog.level`。两种方式——① 改 `logging.properties`;② `-Djava.util.logging.config.file=<自定义.properties>` 完全接管。用 JUL 级别名(`FINE`=DEBUG)。例:看回测里被拒委托(涨停/跌停/T+1,`LOG.debug`)需把 backtest 调到 FINE:
```properties
com.jujin.agent.backtest.level = FINE
```

**文件日志与轮转**(系统属性):

| 配置项 | 作用 | 默认 |
|---|---|---|
| `-Dfreeway.log.file=<path>` | 启用文件日志(`=auto` → `logs/<app.name 或 freeway>.log`) | 关(仅控制台) |
| `-Dfreeway.log.file.max-size=<bytes>` | 单文件轮转大小 | `104857600`(100 MB) |
| `-Dfreeway.log.file.max-history=<n>` | 保留历史文件数 | `30` |
| `-Dfreeway.log.file.compress=<bool>` | 轮转文件 gzip | `true` |

**格式**:`-Dfreeway.log.format=simple`(或 env `FREEWAY_LOG_FORMAT=simple`)→ 用 JUL 默认 SimpleFormatter 取代 Freeway 自带格式;其它值忽略并告警。

### 6. CLI(仅 `free-agent-cli`)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `FA_API_URL` | CLI 连接后端的地址 | `http://localhost:8080/api` |

---

## 提供方式与优先级

所有配置由 **应用入口 `AgentConfigLoader` 装配进 `AppConfig`,各层经 `@Value` 消费**。

提供渠道(优先级 **低 → 高**):

```
~/.free-agent/config.json  →  application.*(classpath)  →  FREEWAY_* 环境变量  →  CLI 参数(--key=value)
```

此外:

- **裸环境变量 / `-D` 系统属性** 对上表所有 `UPPER_SNAKE` 键直接生效
  (如 `export LLM_API_KEY=sk-xxx` 或 `-DLLM_API_KEY=sk-xxx`)。
- **API key 类**(`LLM_API_KEY` / `INFOWAY_API_KEY` / `NOTIFY_WEBHOOK_URL`)额外支持 `FREEWAY_` 前缀变体;
  且 `LLM_API_KEY` 缺省时自动回退到 `DEEPSEEK_API_KEY`。
  完整级联:`sysprop → FREEWAY_sysprop → env → FREEWAY_env → config.json`。
- **`config.json`** 支持嵌套对象:会被递归扁平化并生成 `UPPER_SNAKE` 别名
  (如 `{"diagnosis":{"debateCompress":true}}` → 键 `diagnosis.debateCompress` 与 `DIAGNOSIS_DEBATE_COMPRESS`)。

### 环境变量示例

```bash
export LLM_API_KEY=sk-xxxx
export LLM_DEEP_MODEL=deepseek-v4-pro
export DIAGNOSIS_DEBATE_ROUNDS=3
export NOTIFY_WEBHOOK_URL=https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=xxx
```

### `~/.free-agent/config.json` 示例

```json
{
  "LLM_API_KEY": "sk-xxxx",
  "LLM_BASE_URL": "https://api.deepseek.com/v1",
  "LLM_FAST_MODEL": "deepseek-v4-flash",
  "LLM_DEEP_MODEL": "deepseek-v4-pro",
  "AGENT_INVEST_STYLE": "value",
  "MEMORY_MAX_ENTRIES": 50,
  "hithink": {
    "apiKey": "sk-fuyao-xxxx"
  },
  "ratelimit": {
    "hithinkMinIntervalMs": 2000
  },
  "NOTIFY_WEBHOOK_URL": "",
  "diagnosis": {
    "debateRounds": 3,
    "riskRounds": 2,
    "debateCompress": false
  }
}
```

---

## 配置提供机制(架构)

free-agent 是建立在 Freeway 之上的单一应用,**应用入口即配置提供者**:

- `app/AgentConfigLoader.java`(在 `AgentApp.main` 经 `.config(...)` 装配)是唯一 provider,产出**完整的** `AppConfig`:
  合并 `config.json`(嵌套扁平 + `UPPER_SNAKE` 别名)+ 框架级联(application.* → profiles → `FREEWAY_*` env → CLI)
  + API key 补全(`FREEWAY_` 前缀 + `DEEPSEEK→LLM` 回退)。
- 各层通过 `@Value`/注入从容器消费配置,**不 import 任何配置类**。
- 解析级联封装在 `app/ConfigBootstrap.java`,供 `AgentConfigLoader` 与少数「容器启动前」的门控使用
  (`AppModule` / `AnalysisModule` / `AgentApp` 判断 LLM key 是否就绪)。

> 历史上的 `ConfigStore`(data-store)与 `Config`(app)已移除;配置权威统一收归 app 入口。
