# DSL 生命周期管理基座

> 状态：**E5c-3 + E8 已实现**（2026-12-16）：`FactorDslRegistry` 的 create/get/list/状态迁移、usage 引用索引、审计、GC/purge、HTTP 生命周期管理面均已落地（`FactorLifecycleHandlers`）；**E6/E8 StrategySpec** 已落地版本化存储、publish/retire/GC/审计与 `/api/strategies`（见 `docs/strategy-spec.md`）；不新增 chat 工具（工具面以运行时 `/api/tools` 为准）。
> 目标：为因子 DSL（以及后续 StrategySpec）提供统一的识别、版本、状态、引用、
> 废弃和清理能力；不让每个消费方各自维护一套“哪些定义还能用”的判断。
> 当前范围：`factor-dsl` 已落地（E1–E5c）；`strategy-spec` 由 E6/E8 `StrategySpec`/`StrategyRegistry` 落地声明/校验/版本化/publish/retire/GC/审计（独立注册表与存储，不复用 factor registry 文件结构）。

## 一、为什么需要独立基座

只有 parser + validator 不够。没有注册表会出现：

- 同一个 `id` 被并发写成两个版本
- 已发布因子被删除后，旧策略/回测无法复现
- 废弃因子仍被新策略悄悄引用
- 校验报告/面板缓存/回测结果各自引用，清理时漏删或误删
- DSL 语法升级后，旧源码无法判断该用哪版解析器

所以 DSL 基座必须回答六个问题：

1. **这是什么 DSL？**（识别）
2. **哪个版本、哪份源码、哪个校验报告？**（身份）
3. **现在是什么状态？**（生命周期）
4. **谁在引用它？**（使用关系）
5. **还能不能新建引用？**（废弃）
6. **什么时候可以安全删除？**（清理）

## 二、通用模型

```text
DslArtifact
  kind:            factor | strategy
  language:        factor-dsl | strategy-spec
  dslVersion:      1
  fieldRegistry:   2
  id:              slug
  version:         int (从 1 开始)
  ref:             <kind>:<id>@<version>
  status:          draft | validated | published | deprecated | disabled | retired | deleted | purged
  source:          string
  sourceHash:      sha256
  owner:           userId
  createdAt / updatedAt
  validation:      validationId / sourceHash / dataRevision / reportHash
  deprecation:     { reason, replacementRef?, deprecatedAt, removeAfter? }
  tags / name / description
```

因子是第一个实现：

```text
factor:<id>@<version>        # 内部稳定引用
custom:<id>@<version>        # 因子面板/策略引用的公开形态
```

不建议把 `latest` 写进策略/回测；运行中的引用必须 pin 到具体 version。

## 三、识别

### 3.1 语言识别

`DslLanguageRegistry` 维护：

```text
language      parser/validator/evaluator
factor-dsl@1   FactorDslV1
```

- 创建时必须显式写 `language=factor-dsl`、`dslVersion=1`。
- 读取时先按 `language + dslVersion` 找 parser；找不到返回
  `UNSUPPORTED_DSL`，**不猜测**、不降级到最新 parser。
- 源码首关键字 `factor` 只用于辅助检测；元数据是权威来源。
- 新 major 版本另建 parser；旧版本至少保留只读解析能力，直到迁移完成。

### 3.2 字段注册表识别

字段注册表也有版本：

```text
fieldRegistry=2   # 行情/基本面/行业字段集合（v2: volume 统一为股）
```

- 因子发布时记录 `fieldRegistry`。
- 读取/校验时比较当前注册表；字段被删除/改名 → `FIELD_REGISTRY_MISMATCH`，
  进入 `needs-revalidate`，不静默用新字段解释旧源码。
- 字段新增通常兼容；字段语义变更必须升级版本。

## 四、状态机

```text
draft ──validate──▶ validated ──publish──▶ published ──deprecate──▶ deprecated ──retire──▶ retired ──purge──▶ purged
  │                    │                       │                          │
  └──discard──▶ deleted └──discard──▶ deleted  ├──disable──▶ disabled     └──restore──▶ published
                                               └──restore──▶ published
disabled ──restore──▶ published
retired ──purge──▶ purged
deleted ──purge──▶ purged
```

状态含义：

| 状态 | 新引用 | 已有引用运行 | 可修改 |
|---|---|---|---|
| `draft` | 否 | 否 | 是 |
| `validated` | 否 | 仅研究/校验 | 否（新建版本） |
| `published` | 是 | 是 | 否 |
| `deprecated` | 否（显式例外需审批） | 是（版本 pin） | 否 |
| `disabled` | 否 | 否（紧急熔断） | 否 |
| `retired` | 否 | 只读归档；不再新运行 | 否 |
| `deleted` | 否 | 否；元数据 tombstone | 否 |
| `purged` | 否 | 否；仅审计事件保留 | 否 |

### 4.1 转换规则

| 转换 | 前置条件 | 审批 |
|---|---|---|
| draft → validated | `POST /api/factors/{id}/validate`（`FactorDslValidationService.validateAndMark`）在样本上校验；`valid=true` 且覆盖率 ≥ 60% 才晋升 | 无（管理面已走 AdminAuth） |
| validated → published | 用户确认；记录校验报告/字段版本 | 必须 ASK |
| published → deprecated | 填写原因；可指定 replacement | 必须 ASK |
| deprecated → published | 重新校验通过 | 必须 ASK |
| published/deprecated → disabled | 紧急熔断 | 必须 ASK |
| disabled → published | 重新校验；确认风险解除 | 必须 ASK |
| deprecated → retired | 无 active 引用，或显式迁移完成 | 必须 ASK |
| draft/validated → deleted | 无引用；软删除 tombstone | ASK（草稿可无） |
| retired/deleted → purged | 超过保留期；无引用；备份完成 | 管理员 + ASK |

`published` 永远不能直接硬删除；必须先 deprecated → retired → purge。

## 五、使用关系

### 5.1 引用类型

```text
FactorUsage {
  factorRef,
  subjectKind: strategy | scoring-profile | factor-panel | backtest-run,
  subjectRef,
  firstSeenAt,
  lastSeenAt,
  active: bool
}
```

- **策略/Profile**：发布或保存时登记为 active 引用。
- **回测 run**：登记为历史引用；run 结束后仍保留 provenance。
- **因子面板**：构建时登记；面板失效/清理时更新。
- **研究草稿**：不登记为正式引用，避免草稿阻止清理。

### 5.2 使用查询

`factor_usage` / `GET /api/factors/{id}/usage` 返回：

```json
{
  "ref": "custom:low_vol_dividend@1",
  "active": [
    {"kind": "strategy", "ref": "strategy:lowvol_v2"},
    {"kind": "scoring-profile", "ref": "profile:lowvol"}
  ],
  "historical": [
    {"kind": "backtest-run", "ref": "bt_2026..."}
  ],
  "lastUsedAt": "2026-12-14T..."
}
```

废弃/删除前必须查这个索引；不能只扫描当前目录。

## 六、存储布局

```text
$HARNESS_DATA_DIR/factors/
  registry.json                         # 索引：id → versions/status/latest
  custom/
    low_vol_dividend/
      v1.json                           # source + metadata + sourceHash
      v2.json
  validations/
    low_vol_dividend/
      v1/
        <validationId>.json             # 报告；不存源码全文
  usage/
    low_vol_dividend.json               # active/historical 引用
  archive/
    low_vol_dividend/v1.json            # retired 后的只读归档
  tombstones.jsonl                      # 删除/清理审计（只追加）
  locks/                                # 每 id 的版本分配锁
```

规则：

- `registry.json` 原子写（`AtomicWrite.writePrivate`），每次版本变更更新。
- 版本分配在 `locks/{id}.lock` 或进程内 `synchronized` + CAS 完成；
  同一 id 不允许并发创建同版本。
- `v*.json` 与 registry 不一致时以 registry 为准并记录 `REPAIR`；不自动覆盖源码。
- 因子源码不是密钥，但属于用户研究资产，文件 0600。
- 全量放用户级数据目录；单用户平台不做 tenant/RLS。

## 七、操作与接口

### 7.1 管理 API

```text
GET    /api/factors?status=&tag=&limit=
GET    /api/factors/{id}
GET    /api/factors/{id}/validation     # persisted validation report
GET    /api/factors/{id}/usage
POST   /api/factors                     # create draft
POST   /api/factors/{id}/versions       # create next draft from existing version
POST   /api/factors/{id}/validate
POST   /api/factors/{id}/publish
POST   /api/factors/{id}/deprecate
POST   /api/factors/{id}/restore
POST   /api/factors/{id}/disable
POST   /api/factors/{id}/retire
DELETE /api/factors/{id}/draft          # 仅 draft/validated
POST   /api/factors/purge               # admin；必须 dryRun 预演
GET    /api/factors/purge/preview
```

所有写操作走 `AdminAuth.requireStrict`（或现有 ChatAuthFilter 规则）；
`publish/deprecate/retire/purge` 带原因参数并写审计。

### 7.2 Agent 工具

`factor-lab` 保留创建/校验/读取：

```text
factor_create
factor_validate
factor_get
factor_list
```

生命周期/引用工具默认不放进普通 chat：

```text
factor_usage       # 只读
factor_publish
factor_deprecate
factor_restore
factor_disable
factor_retire
factor_purge       # admin-only
```

这些工具挂在独立 `factor-engineer` 或设置页；若将来加入 chat，必须同步
工具面计数与 `alwaysAsk` 测试。`purge` 永不暴露给普通对话。

## 八、清理（GC）

### 8.1 保留策略

默认值可配置，不在代码里硬编码成永久：

| 对象 | 默认保留 | 动作 |
|---|---:|---|
| 未使用 draft | 90 天 | 软删除，tombstone |
| validated 未发布 | 180 天 | 归档，tombstone |
| deprecated | 365 天 | 仅在无 active 引用时 retired |
| retired | 730 天 | 可 purge |
| validation 报告 | 730 天 | 随版本清理 |
| tombstone | 365 天 | 只保留审计，不保留源码 |

### 8.2 硬删除条件

`purge` 必须同时满足：

1. 状态为 `retired` 或 `deleted`
2. `factor_usage.active` 为空
3. 超过保留期
4. dry-run 已生成删除清单
5. 备份成功
6. 管理员审批

清理只删因子定义/校验报告/归档副本；**不删历史回测结果**，后者保留 provenance
并标记 `sourcePurged=true`。

### 8.3 缓存清理

- 因子面板/评分缓存按 `sourceHash + dslVersion + fieldRegistry + dataRevision`
  失效；purge 时只清理对应 namespace，不扫全目录。
- 旧版本面板目录由现有 factor panel cleanup 逻辑处理；DSL 基座提供
  `ref → cacheKey` 映射，不直接猜测路径。
- 清理失败不阻断主流程，但写审计并在 `/api/metrics` 暴露 `dslCleanupFailures`。

## 九、迁移与兼容

- `dslVersion` 是解析器契约；`fieldRegistry` 是字段契约；两者独立升级。
- 发布时记录 `parserVersion`/`fieldRegistry`/`dataRevision`。
- 读取旧版本：优先用对应版本 parser；至少支持只读校验。
- 迁移工具 `factor_migrate`（后续）生成新版本，不原地改旧文件。
- 已废弃字段/函数在解析时报 `DEPRECATED_FUNCTION` 警告；超过 `removeAfter`
  后拒绝新校验。
- 数据修订号变化：`validated` 标记 stale，发布前必须重新校验。

## 十、审计与权限

- 事件：`created`/`validated`/`published`/`deprecated`/`restored`/`disabled`/
  `retired`/`deleted`/`purged`/`repaired`
- 写入 `audit/factors.jsonl`：时间、actor、id/version、sourceHash、旧/新状态、原因。
- 源码只在创建/读取接口出现；审计只存 sourceHash 与长度。
- 发布/废弃/清理必须审批；`purge` 仅管理员。
- 单用户平台仍保留 actor 字段，便于未来审计；不引入 tenant。

## 十一、实现顺序

1. `DslArtifact`/`DslStatus`/`DslRegistry` 接口 + 文件存储 + 版本 CAS
2. `factor_create/validate/get/list`，先产生 draft/validated
3. `factor_usage` + 策略/回测引用登记
4. `factor_publish/deprecate/restore/disable`
5. `factor_retire` + GC dry-run/purge
6. `StrategySpec` 独立注册表（E6/E7/E8 已落地版本化与 GC）

### 非目标

- 不做因子市场/公开分享
- 不做跨租户/多用户权限
- 不做任意脚本执行；脚本仍需要 D2e Sandbox
- 不把 `latest` 作为生产引用；运行必须 pin version

## 十二、验收标准

- 同一 id 并发创建不会产生重复版本
- `published` 不能被 delete/purge 直接删除
- `deprecated` 仍能让旧策略按 pinned version 复现
- `factor_usage` 能阻止有 active 引用的删除
- purge dry-run 与实际删除清单一致
- 旧 `dslVersion` 源码不会由新 parser 静默解释
- 所有状态变化有审计，sourceHash 可追溯
- GC 不删除历史回测 provenance

## 十三、当前实现（E5c-3）

- **usage 存储**：`factors/usage/{id}.json`（0600 原子写），`entries[]` 每项
  `{ref, subjectKind, subjectRef, active, firstSeenAt, lastSeenAt}`。
  - `recordUsage(subjectKind, subjectRef, factorRefs, active)`：factorRefs 接受
    `custom:id@vN`/`id`/`id@vN` 并归一为 `custom:id@vN`；无效/不存在 ref 先校验并抛
    `IllegalArgumentException`（记录时明确拒绝，不静默忽略）。`active=true` 按
    subjectKind+subjectRef 替换 active 集合（被移除 active 置 false 保留 historical）；
    `active=false` 只 upsert historical（已有记录仅更新 lastSeenAt，不改 active）。
    写失败 **fail-closed**：按快照恢复本次已写/改的 usage 文件（新建的删除、已有的恢复原内容）
    并抛 `IllegalStateException`；`validateUsageRefs(List)` 供 profile store 写文件前预校验。
  - `usage(id)` 返回扁平记录；`usageReport(id, version)` 返回
    `{ref, active:[{kind,ref}], historical:[{kind,ref}], lastUsedAt}`（version 缺省最新；
    lastUsedAt 为 ISO 时间或 null）；`hasActiveUsage(id, version)`。
- **审计**：`auditFile()` = `factors` 同级 `audit/factors.jsonl`（root 无 parent 时
  `root/audit/factors.jsonl`），0600 JSONL（首次创建用 POSIX 权限属性原子建文件）；
  事件字段 `{action,id,version,ref,sourceHash,oldStatus,newStatus,reason,ts,actor,sourceLength}`
  （action: created/validated/published/deprecated/restored/disabled/retired/deleted/purged；
  actor=画像/因子 owner 或调用方 actor 或 system；绝不写 source，只写 sourceLength）。审计追加失败
  记 WARN；`deprecate` 要求 reason 非空（否则 INVALID_ARGUMENT）；`retire`/`delete` 在
  `transition` 的同一 `synchronized(lock)` 区间内检查 active 引用并返回 `IN_USE`（检查+写入原子，
  无 TOCTOU；gc 同样走该路径）。
- **GC**：保留期系统属性 `factor.gc.draftDays`(90)/`validatedDays`(180)/
  `deprecatedDays`(365)/`retiredDays`(730)/`deletedDays`(730)，负/非法回落默认；
  `gcPreview([nowMillis])` 返回 `{generatedAt,candidates:[{id,version,ref,status,action,
  ageDays,reason}],counts:{delete,retire,purge}}`（draft/validated 过期且无 active →
  delete；deprecated → retire；retired/deleted → purge）。`gc(dryRun, actor)` 返回
  `{dryRun,candidates,applied}`，非 dryRun 执行 delete/retire/purge 候选。
- **purge**：`purge(dryRun, actor)` 只处理 retired/deleted 过期且无 active 引用；dryRun
  `{dryRun:true,candidates,purged:[]}` 不改动；实际执行顺序：先读取 artifact 文件字节 → 删除
  `custom/{id}/v{version}.json`（不存在也可；删除失败立即返回不修改 registry、不写 tombstone）→
  写无源码 PURGED registry（`DslArtifact.withPurged`：source/description 清空，`toMap()` 对
  PURGED 不输出 source；写失败尝试恢复刚删的 artifact 文件并返回失败）→ 追加
  `{root}/tombstones.jsonl` 与审计（写入失败记入返回的 `warnings`，不静默）。PURGED 后
  `resolve()` 返回 null、`registry.json`/`get` 不含源码；`list`/HTTP 列表摘要不含 source（详情
  GET 仍可含 source，PURGED 除外）。purge/gc 返回含 `warnings`/`errors` 数组；失败按版本隔离
  不破坏其他版本；无 active 阻断。
- **引用登记集成**：`CustomScoringProfileStore(root, registry)` 在 create/update/delete
  写文件前先 `validateUsageRefs`（无效/悬空 custom ref → IAE 400，不落盘）；create/update 登记
  active `scoring-profile / profile:<id>`（替换当前 active 集合），delete 清除 active；
  usage 写失败 fail-closed 且可观测：create 删除新文件、update 恢复旧内容、delete 恢复旧文件后
  抛 `IllegalStateException`（不留“画像已落盘但 active 丢失/残留”状态）；1 参构造
  registry=null 保持测试隔离（不登记 usage）。`BacktestRunService` submit 带 pinned profile 登记 historical
  `backtest-run / backtest:<jobId>`，同步 execute 登记 `backtest:sync-<uuid>`；
  `DefaultFactorRunService` 全市场写面板后登记 historical
  `factor-panel / panel:<runId>`（均不 blocking purge）。
- **HTTP**（`FactorLifecycleHandlers`，全部 `AdminAuth.requireStrict`，不新增 chat 工具；
  malformed/IO 错误 body 一律 400 且不继续状态迁移；`version` query/body 严格正整数（拒绝小数/
  非数字/溢出/负数/0）；usage 指定不存在 version → 404；列表未知 status/非法 limit → 400；
  create 校验 name 1-80/description≤500/tags≤10 且每个 1-32）：
  `GET /api/factors?status&tag&limit`、`GET /api/factors/{id}?version=`、
  `POST /api/factors`（201）、`GET /api/factors/{id}/usage`（404 不存在）、
  `POST /api/factors/{id}/validate`（写侧样本校验并 draft→validated）、
  `POST /api/factors/{id}/{publish|deprecate|restore|disable|retire}`、
  `DELETE /api/factors/{id}/draft`、`GET /api/factors/purge/preview`、
  `POST /api/factors/purge` 与 `POST /api/factors/gc`（body 必须显式 boolean dryRun，
  否则 400）。错误映射：NOT_FOUND 404 / IN_USE 409 / INVALID_ARGUMENT 400 /
  CONFLICT 409 / STORE_ERROR 500；静态段路由先于 `/{id}` 注册，不影响
  `/api/factors/profiles`。

## 十四、未实现/边界（E5c-3）

- 未实现备份流程（docs 中“备份完成”仅作为未来 purge 前置审批语义记录；当前 purge 不生成备份）、
  `archive/` 目录归档、`locks/` per-id 文件锁（仍用进程内 synchronized，单实例部署假设）。
- registry.json 损坏且无法从 artifact 重建时，read 路径抛 `RegistryCorrupt`，HTTP 返回 500
  `store_error`（不再伪装成 NOT_FOUND / count:0）；artifact 完好的只读重建仍不写回。
- `POST /api/factors/{id}/validate` 为写侧: 对 draft 做样本校验，`valid=true` 且覆盖率 ≥60% 才 `markValidated`；
  `factor_validate` 工具本身仍是只读。校验报告按内容寻址 validationId 落盘 `validations/<validationId>.json`（0600），写盘成功后才状态迁移；`GET /api/factors/{id}/validation` 可读。
- `POST /api/factors/{id}/versions` 为已有 id 创建下一版本 DRAFT（一次仅允许一个未完成 draft），旧版本保持不变；`factor_create` 仍只创建初始版本（同 id CONFLICT）。未带 version 的既有解析仍取最新版本，引用建议 pin 到 `@version`。
- factor-panel 引用登记为 historical provenance（`factor-panel / panel:<runId>`），面板清理/裁剪
  后仍保留，用于追溯不阻塞 purge；backtest-run 同为 historical。
- usage 写入失败 fail-closed（恢复快照并抛异常）；profile store 在其上做文件回滚并抛出可观测异常。
