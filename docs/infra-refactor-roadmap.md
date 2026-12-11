# Harness 吸收与 Infra 重构路线

> 状态：2026-12-11，`main` = `05acf269`。
> 本文替代此前临时使用的 Phase 0–6 编号；后续统一用 **Track / Slice** 编号，
> 避免“Phase 1”同时指吸收计划、Infra 接缝和 ChatAgent 拆分。

## 两条线

### A. 吸收 solon-ai / soloncode 的设计

- **SAEP 事件信封**：统一流事件协议
- **ProgramScheduler / ProgramInbox**：后台程序轮调度
- **Loop**：会话级定时任务
- **Goal**：目标状态机、自动推进、预算与熔断
- **TaskTalent**：子代理委派
- **ACP / Sandbox**：更远的宿主协议与隔离执行

### B. 借这次吸收重构 free-harness Infra

问题不在 `free-harness-infra` 模块大小，而在 chat 运行时的大对象：

| 文件 | 当前规模 | 目标 |
|---|---:|---|
| `ChatAgent.java` | 2104 行 | 运行控制/审批/journal 逐层外移 |
| `ChatHandlers.java` | 已拆分 | 按路由组拆成 10 个类 |
| `TuiMain.java` | 已抽 API/状态 | 只留渲染，协议/状态外移（B5a 完成） |

原则：**纵向切片、行为不变、每刀先补 characterization test**。

## 总览

```text
Track A  Event & Transport
  A1 SAEP envelope + SseChatEventSink + TUI adapter        ✅
  A2 EventSink 接缝（chat/program 共用）                   ✅
  A3 ACP 适配器                                             ⏳

Track B  Session & Run Infra
  B1 ChatSessionRepository                                  ✅
  B2 ChatRunCoordinator（准入/队列/插话/停止）             ✅
  B3a ChatApprovalService（挂起单/模式/审计）               ✅
  B3b ChatJournalService（journal 生命周期/恢复）            ✅
  B3c ChatResumeCoordinator（续跑编排）                      ✅
  B4 ChatHandlers 拆路由组                                  ✅
  B5a TuiApiClient + TuiSessionState                        ✅
  B5b TuiMarkdownRenderer                                    ✅
  B5c TuiChatView + TuiApprovalView                          ✅
  B5d TuiCommandRouter / 分域命令                            ⏳
  B5e TuiMain 只留输入循环                                   ⏳

Track C  Program Runtime
  C1 ProgramScheduler + claimDue                            ✅
  C2 LoopTaskStore + LoopService + loop_*                   ✅
  C3 Goal v2：自动推进 + 预算/停滞熔断 + goal_auto          ✅
  C4 同步只读子代理 `task`                                 ✅
  C5 异步子代理 task_start/task_wait/task_stop              ⏳
  C6 Goal validator（命令/测试通过闸门）                    ⏳

Track D  Protocol & Isolation
  D1 ACP 宿主协议                                           ⏳
  D2 Sandbox 执行隔离                                       ⏳
```

## 已完成切片与提交

| 切片 | 内容 | 提交 |
|---|---|---|
| A1/A2 + B1 | SAEP-only、EventSink、TUI 直读、ChatSessionRepository | `f4a6038c` |
| C1 | ProgramScheduler 接缝 + 实现 | `536facbb`、`4790fedf` |
| C2 | LoopTaskStore / LoopService / loop_* | `e384f499` |
| B2 | ChatRunCoordinator 抽取 | `c503badb` |
| C3 | GoalAutoState / GoalAutoService / goal_auto | `af42cd16` |
| C4 | SubagentProfile / task / SubagentRunTest | `05acf269` |

> 吸收之前还有一段对话管线加固（#159–#205），属于 Track B 的前置清理，
> 不在本文逐条展开；历史见 `CHANGELOG.md`。

## 下一步顺序

1. **B3 HITL + Journal**：把 `ChatHitlStore`、审批模式、`ChatRunJournal` 从
   `ChatAgent` 外移；ChatRunCoordinator 接管运行生命周期。
2. **B4 ChatHandlers**：已按 `send / stream / session / queue / hitl / approval / attachment`
   拆成 10 个类，handler 只做 HTTP 映射。
3. **B5 TUI**：TUI 只消费 SAEP + coordinator 状态，不再持有 chat 运行逻辑。
4. **C5 异步子代理**：`task_start/task_wait/task_stop`，任务队列、结果通知、并发上限。
5. **C6 Goal validator**：命令/测试通过闸门，默认关闭。
6. **D ACP/Sandbox**：最后再接宿主协议与隔离执行。

## 约束

- 不做一次性大重写；每刀保持现有 HTTP/SSE/TUI 行为与错误文案
- `jeno test`、结构门禁、前端资源一致性必须过
- WebUI 当前不维护；后续重做时直接接 SAEP
- 默认关闭自动推进/后台能力；所有写工具仍走审批与硬闸
