# 会话历史持久化

对话历史的主真源仍是 `sessions/sess_*.json`（原子写）；本层补充两件事：

1. **完成态 fsync**：最终回答返回前，历史文件必须真正落盘；
2. **运行旁路日志**：生成中的增量/工具轨迹写入 NDJSON，进程崩溃后恢复出「部分回答」，
   不再只剩一条没有回答的用户消息。

## 主消息流

- `ChatSessionStore.persistSession` → `AtomicWrite.writeForce`（fsync + 原子替换）；
- `sess_*.meta.json` 同样 fsync；
- 消息最多保留 100 条/会话（既有上限）；块序列、工具结果 sidecar、HITL 挂起态语义不变；
- 正常返回的 assistant 最终回答在返回前已落盘；
- 正常 run 结束时，journal 是否写 `end:closed` 取决于最近一次历史追加是否真正落盘；
  落盘失败则 `abandon()` 不写 end，保留 journal 供下次恢复，避免回答丢失后无法重建。
  本进程内该 journal 会被标记跳过恢复，进程重启后再恢复，避免内存中的失败消息与
  恢复消息叠加；若后续同会话追加落盘成功（失败回答已随整份快照写入），会删除该
  遗留 journal，避免重启后重复恢复。用户截断/重发时，只有 `truncateFrom` 的主消息
  文件真正落盘成功才清理 journal；落盘失败时服务端回滚内存、磁盘保持旧快照，journal
  保留供恢复（内存/磁盘一致，重启不出现分支分叉）。HITL 挂起
  run 视为收尾，审批态由
  `hitl-pending` 重建，不靠 journal。
- 恢复前按字节定位最后一条完整行：尾部半行/坏 UTF-8 先截断，再补
  `end:recovered`，避免“恢复标记永远排在坏行后、每次加载重复追加”；最后一条
  完整行没有换行时补换行再写标记。恢复消息必须先落盘，sink 确认后才截断/写标记；
  sink 失败则不改 journal，下次继续恢复。恢复标记写失败时删除 journal（消息已落盘），
  宁缺不重；落盘失败的消息会从内存回滚，避免重试叠加。
- 停止请求与已完成回答的竞态：`persistSession` / `ChatRunJournal.append` 在 IO
  期间临时清掉线程中断位、写完恢复——中断只表示“停止后续工作”，不能让已经生成的
  回答或 journal `end` 因 `FileChannel` 中断而丢失；若中断恰好落在 write 中途，
  journal 检测到 channel 已关闭后会重开、截断本次未完成字节再重试（幂等）；
  `finish` 只有 `end` 真正写成功才置完成，首次失败自动重开重试一次；仍失败时
  关闭 channel（生产每 run 只调用一次 `finish`，若无人再次调用，日志仍无 `end`，
  会落入与崩溃相同的恢复窗口）；重试前按 `goodLength` 截断半行；
- 审批卡（`APPROVAL_REQUEST`）不写主消息流——它是可重建的运行态，刷新后由
  `/api/chat/hitl/pending` 重建交互卡，避免历史里的审批文本与恢复卡重复；
- `/api/chat/history` 同时返回 assistant 的 `blocks`，Web 刷新后按块恢复工具轨迹卡
  （工具结果摘要可见，详情仍按需从 sidecar 读取）；
- 消息截断（编辑重发）与 100 条滚动窗口淘汰都会返回被移除的消息，调用方同步
  删除对应 `ChatBlockStore` sidecar；请求历史/切会话（GET）时还会按当前 `detailRef`
  对账一次，回收旧版本遗留的孤儿全文与 `.txt.tmp` 崩溃残留（有活跃 run/待审批、
  或消息快照为空时跳过；独立标记不占用 chat run 槽位）；
- 深度诊断走独立 `/api/analysis/{code}/stream`，ChatAgent 先落“正在诊断…”；
  `DiagnosisRunService` 在账本 `save` 之后才发 result，Web 回调
  `POST /api/chat/diagnosis`，服务端只读当日账本并补写 assistant 摘要
  （按 code/date 幂等，避免旧日期结论冒充新诊断）。回调捕获发起会话，
  切会话后仍写回原会话；补写先占 `ChatSessionRuns`，与流式 chat 串行。
  页面在 result 前关闭不会触发回调。

## 运行旁路日志

`ChatRunJournal` 写 `sessions/runs/{sessionId}/{runId}.jsonl`；生命周期（开启/收尾/
恢复/封存/清理）由 `ChatJournalService` 管理：

```json
{"t":"start","runId":"r-...","userId":"local","message":"...","ts":"..."}
{"t":"delta","text":"..."}
{"t":"tool","tool":"get_kline","args":"...","result":"...","status":"OK","elapsedMs":12}
{"t":"usage","prompt":100,"cacheHit":50,"completion":20}
{"t":"end","status":"closed"}
```

- 每次 run 一个文件；`start`/工具/8 次事件/结束会 force；
- 日志只在 `chatInternal` 拿到会话运行占位后开启；`Busy`（未拿到运行）不产生日志；
- 完成后保留用于审计；每会话保留最近 50 个 / 7 天，新 run 开启时清理；
- 内容字段截断（message/args/result 4K，delta 累计恢复上限 20K）；
- 与主消息流同目录根（`sessions/`），不跨用户共享；
- HITL 审批恢复也是生成中的 run，`ChatAgent.resume` 同样开 journal（start 消息为
  `[审批恢复]`），续跑中断也能恢复已流出的部分回答。

## 崩溃恢复

`ChatAgent.messages()` / `chatHistory()` 加载会话时：

1. 如果当前会话仍有活跃 run，跳过（避免把正在进行的一轮误判为中断）；
2. 扫描该会话的 `*.jsonl`，没有 `end` 的文件视为中断；
3. 把 delta 文本 + 工具摘要追加为一条 assistant 消息，前缀
   `⚠️ 上次运行在生成中中断（开始于 ...）。以下为已生成的部分内容：`；
4. 给日志补写 `{"t":"end","status":"recovered"}`，避免重复恢复；
5. 主消息流按原有 `ChatHistoryBuilder` 分层回放，恢复消息也参与历史预算。

```mermaid
sequenceDiagram
  participant C as ChatAgent
  participant J as runs/{sid}/{runId}.jsonl
  participant S as sess_*.json
  C->>J: start / delta / tool / usage
  Note over C: 进程崩溃（无 end）
  C->>J: 重启后扫描，发现无 end
  C->>S: 追加「⚠️ 上次运行中断 + 部分内容」
  C->>J: 补写 end:recovered
```

## 边界

- **不自动重跑**：恢复只展示已生成部分；是否继续由用户决定。
- **不恢复 SSE**：前端重新请求历史看到恢复消息，不重放流式事件。
- **HITL 挂起**：审批挂起收尾写 `end:suspended`，恢复扫描跳过；审批态由 `hitl-pending` 重建。
- **恢复标记失败**：`end:recovered` 写失败不删除 journal，归档为 `.marker-failed` 保留审计且不被 `.jsonl` 扫描重复恢复。
- **极小重复窗口**：若崩溃恰好发生在「assistant 已落盘、journal 尚未写 end」之间，
  恢复可能多一条重复部分；概率极低，未做跨文件事务。
- **日志不是主历史**：清理/删除会话会删除对应运行日志；主真源仍是 `sess_*.json`。
- **敏感内容**：日志含用户消息/工具摘要，与 sessions 同权限；不额外加密。
- **不保留完整工具结果**：journal 只存摘要（4K），全文仍在 `ChatBlockStore` sidecar。
- **上限**：恢复文本 20K；工具摘要最多 30 条。

## 测试

- `ChatRunJournalTest`：完成 run 不恢复、listener 委托、中断 run 恢复一次并补 end、
  `interruptBitDoesNotLoseJournalEnd`、`closedChannelIsReopenedForJournalEnd`、
  `failedEndKeepsFinishRetryable`、`partialTailIsTruncatedAndRecoveredOnce`、
  `validTailWithoutNewlineKeepsContent`、`markerWriteFailureDoesNotReturnRecovered`、
  `recoverySinkRunsBeforeJournalMark`、`recoverySinkSuccessMarksJournal`、
  `abandonedJournalRemainsRecoverable`、`AbandonedJournalSealTest`、
  `ChatTruncateSealTest`、`truncateReportsPersistFailure`、
  空 persistence 安全。
- 既有 `ChatSessionStoreTest` / `RestartResumeTest` 覆盖主消息流与 HITL 重启；
  `check-structure` 校验文件布局。
