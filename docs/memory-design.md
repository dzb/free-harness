# 记忆线设计：身份域 / 读路径排序 / 写通路巩固

> 状态：**已实施**（M1/M2/M3 于本周期完成）。定位：记忆是**基础设施不是功能**——
> ①身份域、③读路径排序、②巩固管线是一个分层系统的三张施工图，不是并列功能清单。
> 上游：`docs/agent-autonomy-design.md`（自主能力周期已收官）。

## 0. 现状与问题

三层记忆已划界（`MemoryStore`=长期沉淀 / `ChatSessionStore`=对话原始流 /
`DiagnosisMemory`=per-ticker 复盘），但三个缺口：

1. **无身份域**：`MemoryStore` 全局单桶（javadoc 假设"市场认知不因账户隔离"——
   对 stock/pattern 成立，对 user/feedback 不成立：用户偏好天然 per-account）
2. **读路径零排序**：`search` = FTS MATCH + LIKE 兜底 + TTL 过滤，合并后按插入序截断；
   无时效衰减、无重要性权重、无访问强化
3. **写通路靠自觉**：对话 → 长期记忆只有模型显式 `memory_write` 一条路；
   digest 类型只有诊断在写，对话无自动沉淀

## 1. 依赖顺序（专业判断）

```text
①身份域（schema）→ ③读路径排序 → ②巩固管线
```

理由：②自动沉淀放量后，无排序的检索质量**不升反降**（新噪声淹没旧经验——
mem0 类系统的经典翻车点）；③排序依赖①身份域（"该用户的偏好"与"agent 全局教训"
必须先能分开才能分开排序）。②放量的护栏之一就是③。

## 2. M1——身份域 + 混合排序

### 2.1 身份域：按类型决定 principal（显式化既有隐含正确性）

```text
user / feedback          → principal = accountId（per-account）
stock / pattern / digest → principal = "harness"（agent 的市场经验，跨账户共享）
```

- `memories` 表加 `principal`（缺省 'harness'）、`hits`（缺省 0）两列（ALTER 幂等迁移）
- **写入口强制**：`write(account, type, ...)`——account-scoped 类型取 account
  （null → "default"），其余类型强制 "harness"（调用方传什么都没用）。
  **身份域是架构保证，不是 prompt 约定**——agent 无从写错别人的桶
- 读取并集：检索按 `principal IN (当前账户, 'harness')`——一次召回同时拿到
  "你的偏好"和"我的教训"

### 2.2 读路径：四因子混合排序（全部 SQLite 现有列可支撑）

```text
score = 0.45·text   （FTS 命中 1.0 / 标题 LIKE 0.8 / 正文 LIKE 0.6，取 max）
      + 0.25·recency（exp 衰减：half-life 按类型——user 180d / pattern 60d /
                      stock 30d / digest 7d，与 TTL 语义一致：TTL 是硬过期，
                      衰减是软排序）
      + 0.20·importance（已有 1-5 列，归一 /5）
      + 0.10·reinforcement（min(1, ln(1+hits)/3)——召回即强化，spaced repetition）
```

- `hits` 列 + 命中即 +1（写穿，SQLite 便宜）；`searchRanked` 排序后返回
- 明确**不引入向量库**：单用户工具、记忆量千级，FTS+衰减拿 80%；paraphrase 类
  查询才需要 embedding（留后续可选，不进本批）

### 2.3 注入收口：MemoryContextBuilder

新增 `market/memory/MemoryContextBuilder.build(store, account, query, budgetChars)`
——"已知用户偏好 / 相关个股认知 / 相关教训与模式"三段带预算上下文块。
chat（preamble 注入）、诊断（getAnalystContextForPrompt 归口）、心跳（digest 注入）
**三处消费方统一走这一个口**——现在是三处各拼各的格式。

## 3. M2——写通路：会话收尾巩固（两级管线）

```text
L1 会话收尾提炼（触发：会话清空 / 闲置超时 / 心跳盘后）：
   fast model 读本轮对话 → 结构化提取 {preferences, facts, conclusions, nothing}
   → preferences/facts 落 user/feedback（per-account 永久）
   → conclusions 落 digest（7d 自然过期）
   提炼提示词强制保守："只提取可复用的持久信息，寒暄/过程性内容一律丢弃"
   会话文件打 digested 标记（幂等）
L2 周期升格（挂 auto_reflect 06:00）：
   近 24h digest → 跨会话模式识别 → 升格 pattern/user
   （"连续三轮要求先看资金面" → user 类型："偏好先资金面后技术面"）
```

放量护栏四道：提炼保守性、每会话提量上限（≤N 条）、key 约定去重（INSERT OR REPLACE）、
③排序兜底。**M2 依赖 M1**——没有排序，不能开自动沉淀。

## 4. M3——巩固打磨

- L2 周期升格全量接线 + 强化统计观测（hits 分布/类型存量/衰减曲线 → /api/memory 扩展）
- 注入格式打磨（chat/诊断/心跳三处消费方验收）

> 落地注（审计修正 2026-11-12）：① digested sidecar 升级为**水位线**语义——重启续聊
> 复用 sid 后只提炼水位之后的新消息（原会话级布尔会使新内容永不提炼）；② 提炼前
> 对活消息列表做 synchronized 快照（防并发 addMessage 的 CME）；③ clearSession 的
> 提炼改异步（同步 fast model 会拖住 HTTP DELETE 数分钟）；④ account 贯通：chat 注入
> 与 memory 工具绑定共用 userId→account 同一映射（原注入钉死 default、写入按 userId，
> 两端不一致）；⑤ 写入全失败时水位不推进（可重试，原实现写失败也标记=永久丢数据）；
> ⑥ 无账户上下文的调用方（心跳）禁止写 user/feedback（防非用户产物污染 default 桶）；
> ⑦ 闲置阈值 720→420 分钟（06:00 覆盖前一晚盘后时段）。
>
> 落地注（实施完成）：① 观测面为 `GET /api/memory/stats`（类型存量/principal 分布/
> hits 榜/过期未清）——注意与 `GET /api/memory` 区分（后者是 DiagnosisMemory 诊股复盘）；
> ② 诊断归口：ResearchManager（DAG ctx2 与 agent runner userMessage）前置
> MemoryContextBuilder 块——诊断目前无账户上下文，取 default ∪ harness 并集
> （多账户接线留后续）；③ 心跳不注入记忆块（其工具面已有 memory 组，agent 自主
> memory_search 检索——自主路径优于静态注入，属设计决策非遗漏）。

## 5. 明确不做

- 向量/embedding 检索（依赖 + 规模不匹配，FTS+衰减拿 80%）
- 记忆图谱/关联边（复杂度先不背）
- 跨 agent 记忆共享协议（单 harness 单 agent）
- 记忆编辑 UI（markdown shard 只是人读导出，改文件不回灌库；编辑走 memory_write/API）

## 6. 验收

- M1：账户写入隔离（A 账户写的 user 记忆 B 账户搜不到）、排序序（高重要+新 > 低重要+旧）、
  hits 强化可观测、builder 三段格式与预算截断
- M2：一轮含偏好的对话收尾后 user 记忆出现且只出现应提取的条目；重复收尾幂等
- M3：L2 升格一条真实 case
