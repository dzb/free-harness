# 本地存储规范

> 路径单一真源 = `kernel.DataLayout`（free-harness-kernel，2026-11-19 S3-3）；连接串单一口径 = `DataLayout.sqliteUrl()`。
> 所有权判据：**app 级 = 公共/可再生（机器共享）；用户级 = per-OS-user 私有**。

---

## 目录结构

```
<install>/data/                        # ★ app 级（部署态首选；HARNESS_APP_DIR 强制重定向）
                                       #   启动自检一次定死，按顺序命中即停：
                                       #   1. harness.app.dir / HARNESS_APP_DIR 显式设置 → 用它
                                       #      （sysprop 优先于 env，与其他配置级联一致）
                                       #   2. 部署态且 <install>/data/market.db 是普通文件 → 用它
                                       #   3. 部署态且 $HARNESS_DATA_DIR/data/market.db 是普通文件 → 用它
                                       #   4. 部署态且两处都无库（首启）→ <install>/data 可写就用它，
                                       #      否则 $HARNESS_DATA_DIR/data（必须可写）
                                       #   5. 开发态（无 JAR / target|build 下 / .m2 依赖 jar）
                                       #      → $HARNESS_DATA_DIR/data（缺省 ~/.free-harness/data）
                                       #   「有库」只认 market.db 是普通文件（目录存在不算）；
                                       #   选中的目录必须可写，不可写 → 启动失败（不静默改道），
                                       #   错误信息含路径 / 属主 / chown 与 HARNESS_APP_DIR 两条出路
├── market.db                          # 行情主库（~1.9GB，详见下文 Schema）
├── experiments.db                     # agent 实验库（回测 runs + 验证账本）
├── memory/                            # agent 长期记忆（跨 OS 用户共享）
│   └── {type}_{hash}.md               #   五类型 markdown 分片（user/feedback/stock/pattern/digest）
└── cache/                             # JSONL 缓存（可重抓）
    ├── news/{code}.jsonl              #   新闻（滚动，每代码 ≤200 行）
    ├── fundflow/{code}.jsonl          #   资金流（同上）
    ├── announcements/{code}.jsonl     #   公告
    ├── consensus/{code}.jsonl         #   一致预期
    ├── sectors/{source}_{type}.jsonl  #   板块快照（date-keyed upsert）
    ├── stocks.jsonl                   #   [旧] 股票名索引（已收敛到 market.db.stock_master；仅无库模式/一次性导入）
    ├── stock_info.jsonl               #   [旧] 行业/概念富化（已收敛到 market.db.stock_enrichment；仅无库模式/一次性导入）
    └── stock_info_history.jsonl       #   [旧] 分类变更历史（已收敛到 stock_industry_history；仅无库模式/一次性导入）

$HOME/.free-harness/                   # ★ 用户级（HARNESS_DATA_DIR 可重定向）
├── config.toml / config.json          # 统一配置（TOML 优先；AppConfigLoader 摊平 + 别名）
├── data/                              # app 级池的用户级落点（开发态唯一点；
                                       #   部署态：安装目录无库时用它，首启安装目录不可写时兜底）
├── accounts/{id}.db                   # 每账号全态（文件即账号，目录扫描即注册表）
├── sessions/                          # 对话会话（sess_*.json + `{userId}.{accountId}.session`（默认账户另写旧 `{userId}.session`） + sess_*.meta.json 归属 + sess_*.digested 水位线 + hitl-pending.json 审批挂起态（完整 suspension/run/decisions，0600）+ goals/{sid}.json 会话目标 + runs/{sid}/{runId}.jsonl 运行旁路日志）
│   └── attachments/{userId}/          #   chat 附件（chat 附件支持；内容不进会话历史）
├── profiles/{userId}.json             # 用户画像
├── audit/factors.jsonl                # E5c-3 DSL 审计（created/validated/published/...；0600；含 actor/sourceLength，不含 source）
├── strategies/{id}/v{version}.json    # E6/E8 StrategySpec 版本文件（0600 原子写；旧 strategies/{id}.json 兼容只读视为 v1/PUBLISHED）
├── strategies/tombstones.jsonl        # E8 策略 GC purge tombstone（0600 追加）
├── audit/strategies.jsonl             # E8 策略生命周期审计（created/updated/version_created/published/retired/deleted/purged；0600；无源码）
├── factors/                           # 因子 DSL 资产（registry.json + custom/{id}/v*.json；0600）
│   ├── profiles/{id}.json             # E3 自定义评分画像（0600）
│   ├── usage/{id}.json                # E5c-3 引用索引（active/historical，0600）
│   ├── tombstones.jsonl               # E5c-3 purge tombstone 追加日志（0600）
│   └── values/
│       ├── {runId}/{date}.json         # E2 因子运行截面值（.completed marker）
│       ├── panels/{sha256(key)}/{date}.json  # E5a 自定义因子面板（0600；E5c-2 支持 stats/cleanup 按最旧日期整日裁剪到 factor.customPanel.maxBytes 默认 512MB，清理陈旧 tmp/空 key 目录；读写持共享锁、cleanup 持写锁+DbActivityGuard 真实互斥，symlink 跳过）
│       ├── status/{runId}.json         # E4 运行状态（0600，跨重启恢复）
│       └── latest/{sha256(ref)}.json   # E2 latest run 指针
├── alerts.json.bak-migrated           # 旧版全局预警（已迁移到账户库 account_alerts，保留备份）
├── tui_history                        # TUI 命令历史
├── diagnosis/                         # 诊断域（JSONL 真源 + FTS 派生）
│   ├── history/{M}_{CODE}.jsonl       #   诊断历史（per-stock，append-only）
│   ├── index/{M}_{STYLE}.jsonl        #   风格索引（per-style，跨股查询）
│   ├── memory/{code}_{style}.json     #   反思记忆（Phase A/B）
│   ├── checkpoint/{code}_{market}.json#   诊断检查点（24h TTL）
│   └── search.db                      #   FTS5 派生索引（可重建，DiagnosisSearchIndex）
├── thesis/{CODE}.jsonl                # 投资论点账本（append-only 修订，ResearchAbility）
├── notes/notes.jsonl                  # 研究笔记（append-only，ResearchNoteStore）
├── audit/approvals.jsonl              # 审批决策审计（append-only；参数只存指纹，不轮转）
├── schedules/research-tasks.json      # 自定义研究任务（只读 brief；含定时/手动 lastRun 状态）
├── outputs/                           # 生成物（可重算；每日 04:00 cleanup）
│   ├── reports/{id}.md                #   研究导出报告（export_research_report；/api/reports；不参与 30 天清理）
│   ├── score-cache/{sid}_{ver}_{date}.jsonl
│   ├── backtest/result_<ts>.json      #   回测结果（>30 天清理）
│   ├── backtest/calibration/{id}/matrix.json  # 标定矩阵（WeightCalibrationService）
│   ├── batch/{date}/scores.jsonl      #   批量评分（>30 天清理）
│   └── recommendations/*.json         #   每日荐股（>30 天清理）
├── runtime/                           # 持久运行态（**跨重启必须保留**）
│   ├── boot.json                      #   首启/就绪状态
│   ├── scheduler.json                 #   调度任务状态（AtomicWrite）
│   ├── heartbeat.json                 #   心跳水位线 + 最近报告（AgentHeartbeat，AtomicWrite）
│   ├── tencent_rate_limit.json        #   腾讯熔断状态（重启保持）
│   ├── backfill/progress.json
│   └── checkpoint/{code}_{market}.json
├── logs/                              # 应用日志（freeway.log.file 控制，日轮转 gz）
└── store/h2/                          # （遗留只读）H2 时代库，不再写入
```

> **易失文件不在这里**：`http.port` / `app.pid` 是会话级文件（重启即失效），由
> `DataLayout.ephemeralDir()` 决定落点，见下节。`runtime/` 里的其余文件（水位线、熔断态、
> 心跳、调度）**必须跨重启保留**，不会被搬走。

## XDG 布局与老用户兼容

**新装默认走 XDG 规范目录；检测到 `~/.free-harness` 的老用户继续沿用旧布局。**

用户数据根（accounts/sessions/diagnosis/audit/outputs/profiles/users）按顺序命中即停：

1. `HARNESS_DATA_DIR`（或 `-Dharness.data.dir`）—— 显式意图，永远最高
2. `~/.free-harness` **存在且是目录** —— 老用户，布局保持不变
3. `${XDG_DATA_HOME:-$HOME/.local/share}/free-harness` —— 新装

config / logs 跟随同一判定：

| 路径 | 1. 显式覆盖（永远最高） | 2. legacy（老用户） | 3. 新装（xdg） |
|---|---|---|---|
| **用户数据根**<br>accounts/ sessions/ diagnosis/ audit/ outputs/ profiles/ users/ runtime/ | `HARNESS_DATA_DIR` / `-Dharness.data.dir` | `~/.free-harness` | `${XDG_DATA_HOME:-$HOME/.local/share}/free-harness` |
| **config**<br>config.toml（优先）/ config.json（LLM key）/ mcp.json | `HARNESS_CONFIG_DIR` / `-Dharness.config.dir` | 用户数据根 | `${XDG_CONFIG_HOME:-$HOME/.config}/free-harness` |
| **logs** | `HARNESS_LOG_DIR` / `-Dharness.log.dir` | `<用户数据根>/logs` | `${XDG_STATE_HOME:-$HOME/.local/state}/free-harness/logs` |
| **易失 port/pid**<br>http.port / app.pid | `HARNESS_RUNTIME_DIR` / `-Dharness.runtime.dir` | `<用户数据根>/runtime` | `$XDG_RUNTIME_DIR/free-harness`（0700）→ 回落 `<用户数据根>/runtime` |
| **app 级数据**<br>market.db / documents.db / experiments.db / memory/ / cache/ | `HARNESS_APP_DIR` / `-Dharness.app.dir` | 走 `appDataDir()` 检测链，与布局模式**无关**（见下） | 同左 |

**app 级（`market.db` 那套）为什么不在 XDG 三选一里**：它是**机器共享**的重资产（CN 全市场约 2GB），
不是"某个用户的数据"。多个 OS 用户应当共用同一份，而不是各自复制一份。所以它保留自己的检测链：
`HARNESS_APP_DIR` → `<install>/data/market.db` 存在 → `<数据根>/data/market.db` 存在 → 首启取安装目录
（不可写则落 `<数据根>/data`）→ 开发态恒 `<数据根>/data`。布局模式只影响链路末端那个"数据根"。

**"显式 > legacy > XDG"** 是五类路径的共同原则：**环境里被动导出的 XDG 变量在 legacy
模式下一律不生效**。config/logs 上这条同样重要——桌面发行版常导出 `XDG_CONFIG_HOME`，若
legacy 下也认，老用户的 config 会被引导到 `~/.config/free-harness/`，而 key 实际在
`~/.free-harness/`，表现就是"我的 API key 丢了"。要单独挪 config/logs 请用
`HARNESS_CONFIG_DIR` / `HARNESS_LOG_DIR`（新变量，避免"删掉 XDG 口子却无替代"的功能收窄）。
新装（xdg）没有既有数据会被孤立，所以那里继续按规范认 `XDG_CONFIG_HOME`/`XDG_STATE_HOME`。

**一致性告警**：legacy 模式下若 `<数据根>/config.toml` 与 `config.json` 都不存在、而
`${XDG_CONFIG_HOME:-$HOME/.config}/free-harness/config.json`（或 `.toml`）存在（极少数用户曾被旧版本
引导过去），启动时打一条 WARN 提示手动确认用哪一份——**只提示，不自动复制、不自动迁移**。

**为什么 legacy 检测优先于"环境里恰好有 XDG_DATA_HOME"**：桌面发行版常导出这类变量。
若按"XDG 优先"，老用户一升级就被指向一个空目录，看起来像"数据全丢了"——而 2GB 行情库
不会自己搬过去。所以只有显式 `HARNESS_DATA_DIR` 能盖过 legacy 检测；被动存在的 XDG 变量
不搬家。显式 `HARNESS_DATA_DIR` 也按 legacy 处理（config/logs 跟随该数据根）。

- 判定口径是"目录存在"即可（空目录也按 legacy，最坏只是保持现状）。

### 两种布局长什么样

老用户（legacy，检测到 `~/.free-harness`）：

```
~/.free-harness/
├── config.toml / config.json  LLM key / search key（0600；TOML 优先）
├── accounts/  sessions/  diagnosis/  audit/  profiles/  outputs/  users/
├── data/                      app 级：market.db 等
├── logs/
└── runtime/                   持久运行态：boot.json、backfill/（水位线）、
    │                         tencent_rate_limit.json、heartbeat.json、scheduler 状态
    └── （http.port / app.pid 已不在这里 → 见下）

$XDG_RUNTIME_DIR/free-harness/      易失，tmpfs，登出即清
└── http.port  app.pid
```

新装（xdg，没有 `~/.free-harness`）：

```
~/.local/share/free-harness/     数据根
├── accounts/  sessions/  diagnosis/  audit/  profiles/  outputs/  users/
├── data/                        app 级：market.db 等
└── runtime/                     持久运行态（同上）
~/.config/free-harness/          config.toml / config.json / mcp.json
~/.local/state/free-harness/logs/
$XDG_RUNTIME_DIR/free-harness/   http.port / app.pid
```

**持久运行态与易失运行态的界线**（这条曾差点做错）：`runtime/` 里放的是**跨重启必须保留**的东西
（首启状态、深补水位线、熔断状态、调度记账），**不能**整体搬进 tmpfs——那会让重启后重新走首启、
深补从零开始。只有 `http.port` / `app.pid` 走 `ephemeralDir()`。

### 怎么确认当前用的是哪种

```bash
curl -s http://127.0.0.1:$(cat $XDG_RUNTIME_DIR/free-harness/http.port)/api/boot/status \
  | python3 -c 'import json,sys; print(json.dumps(json.load(sys.stdin)["layout"], ensure_ascii=False, indent=2))'
```

返回示例（legacy）：

```json
{"appDataDir": "/home/u/.free-harness/data", "source": "home-pool",
 "ephemeralDir": "/run/user/1000/free-harness", "ephemeralSource": "xdg-runtime",
 "mode": "legacy", "configDir": "/home/u/.free-harness", "logsDir": "/home/u/.free-harness/logs"}
```

启动日志也有一行：`数据布局: legacy（检测到 …，沿用旧布局）` 或 `数据布局: xdg（新装，data=… config=… state=…）`。

- 布局模式可观测：启动日志一行 `数据布局: legacy（检测到 …，沿用旧布局）` /
  `数据布局: xdg（新装，data=… config=… state=…）`；`GET /api/boot/status` 的 `layout`
  增加 `mode: "legacy"|"xdg"`（与既有 `source` 并列）以及 `configDir`/`logsDir`。
- `HARNESS_RUNTIME_DIR` 显式设置却不可写 → **启动失败**（不静默回落，与 `HARNESS_APP_DIR`
  同款）；`XDG_RUNTIME_DIR` 只认"已存在且可写"的目录。
- app 级落点（`market.db` 等）**不受影响**，仍走 `appDataDir()` 的检测链。
- `bin/free.sh` 使用同一套解析（含 `last-launch` 指针与日志路径），设了
  `XDG_RUNTIME_DIR` 后前端仍能找到后端，`free.sh --stop` 也能找到 pid/port。

### 验证记录：2026-11-22（legacy 场景实测）

环境：Linux 桌面会话（`XDG_RUNTIME_DIR=/run/user/1000`），存在 `~/.free-harness` → 判定 legacy；
后端为 `dist/bin/free-harness.jar`，手工 `nohup java -jar` 启动（非 `free.sh`）。

`GET /api/boot/status` 的 `layout`：

```json
{
  "appDataDir": "/home/dzb/.free-harness/data",
  "source": "home-pool",
  "ephemeralDir": "/run/user/1000/free-harness",
  "ephemeralSource": "xdg-runtime",
  "mode": "legacy",
  "configDir": "/home/dzb/.free-harness",
  "logsDir": "/home/dzb/.free-harness/logs"
}
```

磁盘核对（**上报值与实际落点逐项对照**）：

| # | 类别 | 上报 | 实测 | 判定 |
|---|---|---|---|---|
| ① | 用户数据根 | `mode=legacy` → `~/.free-harness` | accounts 3 项 / sessions 54 项 / diagnosis 6 项 / outputs 5 项 | ✅ |
| ② | config | `configDir=/home/dzb/.free-harness` | `config.toml`/`config.json` 权限 `-rw-------`（0600） | ✅ |
| — | 反向验证 | 不应出现 `~/.config/free-harness` | **不存在**（未被被动 XDG 引导走） | ✅ |
| ③ | logs | `logsDir=/home/dzb/.free-harness/logs` | 目录有日志文件 | ✅ |
| ④ | 易失 port/pid | `ephemeralSource=xdg-runtime` | `/run/user/1000/free-harness/` 目录 `drwx------`，`mount` 确认为 tmpfs，`http.port` 内容与 `ss` 监听端口一致 | ✅ |
| ⑤ | app 级 | `appDataDir=…/data`、`source=home-pool` | `market.db` 2.0G、`experiments.db` 64K | ✅ |

持久运行态另查：`boot.json`、`backfill/`、`tencent_rate_limit.json`、`heartbeat.json`、
`data_full_pass.date`、`scheduler.json` 全部仍在 `~/.free-harness/runtime/`，**没有**进 tmpfs。

两点说明（不是缺陷）：

- `/run/user/1000/free-harness/` 下只有 `http.port`、没有 `app.pid`——pid 文件由 `free.sh` 写，
  本次是手工启动；用 `free.sh` 启动时两者都会出现。
- `data/` 下没有 `documents.db`——库按需创建，说明 WebUI 知识层尚未被使用过。

这次核对同时验证了「上报路径 = 实际落点」：把 `layout` 暴露到 `/api/boot/status` 的价值正在于此，
否则这类偏差只能靠读代码推断。

## market.db Schema（SQLite WAL）

连接：`DataLayout.sqliteUrl()`（WAL + synchronous=NORMAL + busy_timeout=60s，AgentApp 另加 foreign_keys=ON）。建表全部 `IF NOT EXISTS` 幂等；结构演进走启动迁移（逐表 DDL+复制→行数校验→旧库留档），无需手工干预。

| 表 | 内容 | 键/索引 |
|---|---|---|
| `kline_daily` | CN 日线 OHLCV（raw 原始价，`adjust=NONE`） | PK `(market, code, trade_date)`；索引 `(market, trade_date)` |
| `kline_weekly` / `kline_monthly` | 100% 由日线派生（`POST /api/data/periods/rebuild` 重建） | 同上 |
| `kline_index` | 5 个基准指数日线 | 同上 |
| `factor_daily` | 每日复权因子 `factor = qfq/raw` | `(code, trade_date)` |
| `fin_data_versions` | 财务数据真源（含更正修订 `revision_id`/`visible_date`/`observed_date`；PIT 读取） | PK `(code, report_date, visible_date, revision_id)` |
| `fin_data` | **兼容视图**：每 `(code, report_date)` 取最新可见修订（外部脚本/旧查询用，不再双写） | 视图（底层 `fin_data_versions`） |
| `corporate_events` | 开放事件表（hithink 同步 / 手动 POST `/api/data/factors/{code}`），事件法生成因子 | — |
| `stock_master` | 股票主数据（代码/名称/市场/交易所/板块/地区；原 `stocks.jsonl` 收敛；旧文件仅表空时一次性导入） | PK `(market, code)` |
| `stock_enrichment` | 股票富化当前快照（行业 + concept_tags；原 `stock_info.jsonl` 收敛，表空时一次性导入） | PK `(market, code)` |
| `stock_industry_history` | 分类历史（行业 + concept_tags 按生效日；回测/研究按 asOf 回放） | PK `(market, code, effective_date)` |
| `research_reports` | 卖方研报元数据（东财；标题/机构/分析师/评级/预测 EPS/PE/PDF 链接，不存全文） | PK `info_code`；索引 `(code, publish_date)` |
| `research_report_fetch` | 研报按代码的抓取时间（24h 缓存判定，空结果也写入） | PK `code` |
| `macro_series` | 宏观核心序列（CPI/PPI/PMI/GDP/M2；period `yyyy-MM`/`yyyy-Qn`） | PK `(series, period)` |
| `macro_fetch` | 宏观按序列抓取时间（24h 缓存判定） | PK `series` |
| `universe` | 采集全域（bootstrap 全市场同步，与账户自选语义分离） | PK `code` |
| `universe_history` | 前向宇宙快照（每日代码/名称/ST；回测时点过滤与 `universeCoverage` 依据） | PK `(trade_date, code)` |
| `data_coverage` | K 线覆盖账本（market/code/period → first/last/bars；DataCollector/readiness/CoverageService 消费） | PK `(market, code, period)` |
| `factor_coverage` | 因子覆盖账本（日频：first_date/last_date/factor_version 水印；从 data_coverage 拆出） | PK `(market, code)` |
| `memories` | agent 长期记忆（memory-design.md：五类型 TTL、principal 身份域 user/feedback per-account、hits 召回强化；FTS 派生索引 `memory_fts` 可重建；`memory/` md shard 是人可读导出非真源） | PK `key` |
| `documents` / `documents_fts` | web 检索沉淀知识层（DocumentKnowledgeIndex 建在注入主库=market.db） | PK `id` / FTS |
| `knowledge_documents` / `knowledge_chunks` / `knowledge_chunks_fts` | 文档 RAG 片段层（网页/上传附件/API 笔记；owner 隔离） | doc_id / chunk_id / FTS |

**复权口径**：库内只存 raw（NONE）；读取侧 `KlineStore.query(..., adjust)` 用 factor_daily 本地计算 QFQ/HFQ（HFQ = raw×factor(t)/factor(t₀)）。新日期无因子行时降级 factor=1，由 `forceSyncFromRatio`/`syncFromEvents` 自愈。两条评分/回测入口的口径一致性由 `KlineAdjustConsistencyTest` 钉死（QFQ ≤ raw）。

## accounts/{id}.db Schema（每账号 SQLite WAL）

六表，无 account_id 列（文件即隔离），成交 = trade + holdings + cash 单文件事务：

| 表 | 内容 |
|---|---|
| `account_info` | 账户元数据（id/name/invest_style/initial_cash/created_at） |
| `account_state` | KV（`cash` 可变余额） |
| `account_watchlist` | 账户自选（与 universe 语义分离）；`note`/`trigger_condition` 存关注理由与触发条件 |
| `account_alerts` | 价格预警（与自选同库；独立表以容纳诊断闭环为非自选代码建的预警） |
| `portfolio_holdings` | 持仓分批（FIFO 按 id；成交时全量重写） |
| `portfolio_trades` | 成交流水（append-only） |

## experiments.db Schema（agent 级，跨 OS 用户）

- `backtest_runs` — 回测 job 历史（id/strategy/区间/状态/指标/result_file），**凭据跨重启**；完整 JSON 在 outputs/backtest/
- `invalidation_tickets` — 假设验证账本（PM 失效条件 → 可观测验证单 + 价格型自动预警）
- `calibration_proposals` — 标定提案账本（agent 有实验权无产线权：proposed→approved|rejected 一次定型，基线/候选指标快照随账）

---

## 命名规则

| 数据 | 模式 | 示例 |
|---|---|---|
| 诊断历史 | `diagnosis/history/{MARKET}_{CODE}.jsonl` | `CN_600519.jsonl` |
| 风格索引 | `diagnosis/index/{MARKET}_{STYLE}.jsonl` | `CN_value.jsonl` |
| 反思记忆 | `diagnosis/memory/{CODE}_{STYLE}.json` | `600519_value.json` |
| 账号库 | `accounts/{id}.db`（id = `AccountDbManager.safeId` 白名单） | `default.db` |
| 缓存 | `cache/{topic}/{CODE}.jsonl` | `cache/news/600519.jsonl` |
| 板块快照 | `cache/sectors/{source}_{type}.jsonl` | `sectors/eastmoney_concept.jsonl` |
| 评分缓存 | `outputs/score-cache/{sid}_{ver}_{date}.jsonl` | 版本内嵌文件名 |
| 会话 | `sessions/sess_{id}.json` + `sessions/`{userId}.{accountId}.session`（默认账户另写旧 `{userId}.session`）`（当前索引）+ `sess_{id}.meta.json`（归属/时间，多会话切换器真源）+ `sess_{id}.digested`（巩固水位线） | — |
| chat 附件 | `sessions/attachments/{userId}/{attachmentId}-{name}`（50 个滚动清理；内容不落会话历史，仅随轮注入） | — |
| 审批挂起态 | `sessions/hitl-pending.json`（完整 `suspension` + 可持久化 `run` + `decisions`；0600；>8M 字符只落元数据并降级） | — |
| 会话目标 | `sessions/goals/{sid}.json`（单槽；目标/成功标准/状态/进度/下一步；原子写；随会话删除） | — |
| 运行旁路日志 | `sessions/runs/{sid}/{runId}.jsonl`（start/delta/tool/usage/end；崩溃恢复后补 end:recovered；保留 50 个/7 天） | — |
| 审批审计 | `audit/approvals.jsonl`（append-only：`batch_open` / `decision` / `batch_complete`；参数只存 SHA-256 指纹） | — |

**CODE 规范化**：大写去前后缀，与 `TickerNormalizer.normalize()` 一致——仅 6 位 A 股（`600519`）；非 6 位 = 无效代码。
**MARKET**：仅 `CN`（`Market.detect` 恒 CN）。

## Schema 版本标识

| 存储 | 机制 | 版本变更行为 |
|---|---|---|
| JSONL 缓存（cache/ 全部） | 文件首行 header `{"__schema":"<cacheId>.v<n>"}`（`JsonlCacheBase` 统一读写） | 不匹配 → 缓存作废重抓；无 header 存量 = v1 兼容读 |
| score-cache | 文件名内嵌 `{ver}`（`SCORE_CACHE_VERSION`） | 旧版本不读，按版本淘汰 |
| SQLite | 建表 `IF NOT EXISTS` + 启动迁移（行数校验 + 旧库 `.bak` 留档） | 自动收编，无需手工 |
| 其余单文件（stocks/stock_info/profiles/runtime） | 无 — 整体重写型或可重建 | 随代码重写 |

**何时递增版本：** 行内字段改名/语义变更/结构不兼容。**不需要：** 追加新字段（读取侧默认值兼容）、可再生数据。

## 文件加载机制

| 数据 | 加载时机 | 缓存策略 | 查找 |
|---|---|---|---|
| K线/因子（market.db） | `KlineStore` 按需查询 | WAL 常驻磁盘 | 主键前缀即索引 |
| 账号态（accounts/{id}.db） | `AccountDbManager` 懒打开 + 进程内缓存连接 | WAL 常驻 | 主键 |
| 反思记忆 `diagnosis/memory/*.json` | `DiagnosisMemory` 启动全量加载 | 内存常驻（<1MB） | O(1) |
| agent 记忆 `memory/*.md` | `MemoryStore` 按需读分片 + FTS 查询 | FTS 索引库 + md 真源 | FTS/扫描 |
| 诊断历史/风格索引 | 查询时 `Files.readAllLines()` | 用后即弃 | O(n) 单文件 |
| JSONL 缓存 | 按 asOfDate 查询逐行扫描 | 用后即弃 | O(n) |
| 股票主数据 `stock_master` | `StockInfoIndex` 启动时全量加载（旧 `stocks.jsonl` 仅表空时导入一次） | 内存 HashMap + SQLite `stock_master` | O(1) |
| 画像/预警 | 构造时加载 | 内存常驻 + AtomicWrite 落盘 | O(1) |
| 行业/概念富化 `stock_enrichment` | `StockInfoEnricher.warmup` 全量加载 | 内存 HashMap（5min TTL）+ SQLite 实源；旧 JSONL 仅表空时导入 | O(1) |

---

## 反思记忆（Phase A/B）

> 机制详见代码：`analyst/memory/DiagnosisMemory`（存储+反思）与 `MemoryStore`（agent 长期记忆）——**两套系统**，前者 per-ticker 诊股复盘，后者跨股沉淀认知。

### 核心数据模型

每股票×风格一个 JSON（`diagnosis/memory/{code}_{style}.json`），含完整诊断快照：

```json
{
  "ticker": "600519", "investStyle": "value", "market": "CN",
  "date": "2026-06-01", "decision": "BUY", "confidence": 75, "position": 30,
  "reasoning": "原始诊断推理（分析师报告+论点+辩论）",
  "pending": false,
  "rawReturn": "+12.3%", "alphaReturn": "+5.1%", "holdingDays": "27d",
  "reflection": "方向判断: correct\n=== 逐条验证 ===\n...\n=== 教训 ===\n...",
  "reports": "[{\"role\":\"market\",\"summary\":\"...\",\"sentiment\":\"bullish\"}, ...]"
}
```

### 两阶段流程

**Phase A（诊断完成时）**：序列化 7 份分析师报告 → 快照前次反思到 lastReflections → 写 `{pending: true}`；超 50 条 resolved 轮转清理（pending 永不清理）。

**Phase B（下次诊断 / 手动 `POST /api/memory/{code}/reflect` / 每日 06:00 auto_reflect）**：用 `pending.date` 查决策日收盘价 → rawReturn/alphaReturn（CN 基准 = 沪深300）→ fastLlm 生成结构化反思（逐条验证 7 分析师 + 与上次反思的连续性评估 + 置信度调整建议）→ resolve。

### 注入路径

- **分析师级**：每个 analyst 运行前收到自己上次的判断回顾（`getAnalystContextForPrompt`）
- **PM 校准**：`accuracyStats(ticker)` → 准确率/平均置信度/校准误差注入最终决策（计分规则：方向单 + 同向收益 = win；HOLD 恒 win——已知简化项）
- **反思连续性**：新反思携带上次反思，要求评估教训是否印证

### Memory API

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/memory`、`/api/memory/{code}` | 列出 / 查看完整反思记录 |
| POST | `/api/memory/{code}/reflect` | 手动触发反思 |
| GET | `/api/memory/stats` | 长期记忆观测（类型存量/principal/hits 榜/过期待清）——与 `/api/memory` 家族区分 |
| DELETE | `/api/memory/{code}` | 清除某股票记忆 |

---

## 运行期维护（每日 04:00 cleanup 任务）

| 项目 | 规则 |
|---|---|
| score-cache | 按版本淘汰（legacy 白名单 `value` 例外） |
| backtest/ batch/ recommendations/ | >30 天删除（batch/latest 除外） |
| 诊断检查点 | 24h TTL 自动清理 |
| factors/events | `corporate_events` 审计与事件法因子同步（`/api/data/events/*`） |
