# Harness 吸收与 Infra 重构路线

> 状态：2026-12-18；Track A–C 收口（B/C/D1/D2a–D2d），Track E E1–E9 已收口；CI/Live 已恢复（均仅打 `v*` tag 触发）。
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
| `TuiMain.java` | 258 行 | 只留启动/组装/REPL（B5e 完成） |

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
  B5d TuiCommandRouter / 分域命令                            ✅
  B5e TuiMain 只留输入循环                                   ✅
  B6 回测 PIT/成交假设/缓存可复现性审计                      ✅

Track C  Program Runtime
  C1 ProgramScheduler + claimDue                            ✅
  C2 LoopTaskStore + LoopService + loop_*                   ✅
  C3 Goal v2：自动推进 + 预算/停滞熔断 + goal_auto          ✅
  C4 同步只读子代理 `task`                                 ✅
  C5 异步子代理 task_start/task_wait/task_stop              ✅
  C6 Goal validator（命令/测试通过闸门）                    ✅
  C7a ProgramInbox 核心 + 通知 API（存储/HTTP/会话级联）    ✅
  C7b 子代理终态通知 + TUI /notices 与未读状态             ✅
  C7c Loop / Goal 终态接入 ProgramInbox                    ✅

Track D  Protocol & Isolation
  D1a/D1b ACP v1 只读 stdio 宿主（initialize/new/prompt/cancel/close） ✅
  D2a 工具治理元数据 + /api/tools 暴露                      ✅
  D2a-2 治理策略落地审批（heavy/trade + 长尾 preflight）    ✅
  D2b-1 工具资源预算（并发/排队/输出上限）                  ✅
  D2b-2 后台任务配额 + 资源指标                              ✅
  D2c-1 工具审计事件 seam（内存）                            ✅
  D2c-2 工具审计 JSONL 落盘/轮转/查询 API                    ✅
  D2c-3 审计观测指标（/api/metrics toolAudit）               ✅
  D2d-1 EgressPolicy（web/MCP 出口 allowlist，默认 public）   ✅
  D2d-2 账户/会话边界 characterization                       ✅
  D2d-3 文件与密钥边界（symlink/ZIP Slip/MCP/审计/日志）      ✅
  D2 Sandbox 执行隔离                                       ⏳

Track E  Research Factor Lab
  E1 Factor DSL registry + factor_create/validate/get/list   ✅
  E2 factor_run + DefaultCustomFactorScorer（E5a 后 6000 codes） ✅
  E3 screen_factor + custom profile 接入 BatchScoreEngine     ✅
  E4 factor_run 状态持久化 + 重启恢复                         ✅
  E5a 全市场自定义因子面板 + partial 过滤                     ✅
  E5b 自定义 ScoringProfile 回测评分核心 + PIT/缓存 key          ✅（核心 c6d6aef6；入口/pin/params ec0232e5；完整回测 E2E 1449b919）
  E5c 自定义因子收口（筛选/生命周期/清理）                      ✅
    E5c-1 筛选/批量评分接入 PIT 面板 + params                   ✅
    E5c-2 自定义面板清理/容量治理                               ✅
    E5c-3 DSL 生命周期管理面（usage/HTTP 状态操作/GC）           ✅
    E5c-4 多策略回测画像贯通 + 工具/文档描述收口                 ✅
  E6 StrategySpec 策略规格（/api/strategies + 回测 strategySpecId） ✅
  E7 多策略回测 strategySpecIds 接入 StrategySpec ✅
  E8 StrategySpec 版本化 + publish/retire/GC ✅
  E9 剩余债务收口（D3/D6/D7/D9/D10/D12） ✅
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
| B6 | 回测 PIT QFQ 锚定、宇宙/分类历史、标定动态化与缓存指纹、零股 Exit/停牌 | 本轮审计修复（见 CHANGELOG B6） |

> 吸收之前还有一段对话管线加固（#159–#205），属于 Track B 的前置清理，
> 不在本文逐条展开；历史见 `CHANGELOG.md`。

## 下一步顺序

B1–B5、C5–C7、D1、D2a–D2d 已完成。剩余：

1. **D2e Sandbox**：仅在用户上传脚本/自定义因子、Agent 可执行 shell、不可信 MCP 等触发条件下评估隔离计算 Worker；当前不排期。
2. **A3 ACP 适配器**：D1 已覆盖只读 stdio 宿主；只有出现其他宿主/控制面需求时再开。
3. ~~**CI 恢复**~~ ✅：仓库已转 public，GitHub Actions 恢复；CI 与 live-release 均改为仅 push `v*` tag 触发（日常 push 不再跑 CI）。
4. ~~**债务清理**~~ ✅：E9 已关闭 D3–D12（2026-12-16）；D1/D2/D13 与附件 TOCTOU 边界已于 2026-12-19 收口，`docs/known-debt.md` 当前无未决条目。

## 约束

- 不做一次性大重写；每刀保持现有 HTTP/SSE/TUI 行为与错误文案
- `jeno test`、结构门禁、前端资源一致性必须过
- WebUI 当前不维护；后续重做时直接接 SAEP
- 默认关闭自动推进/后台能力；所有写工具仍走审批与硬闸
