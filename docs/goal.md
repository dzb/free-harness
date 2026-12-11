# 会话目标（Goal）

对话里的「帮我持续跟踪茅台估值」「先补数据再做三档估值」这类**跨轮、多步**请求，
如果只留在某一轮回答里，下一轮很容易丢主线。Goal 把目标变成会话级状态：

- 每会话**单槽**（最多一个目标）；
- 目标、成功标准、进度、下一步、状态随会话持久化；
- 每轮对话把当前目标注入 system 尾部，模型用 `goal_update` 维护进度；
- 前端显示目标条，可暂停/继续/清除。

> v1 **不做**后台自动调度、预算熔断与完成验证器（solon-ai Goal 的
> `PURSUING` 自动轮次/Token 预算/验证器闸门）。本版是**用户驱动的目标状态机**：
> 用户继续提问，模型在每轮里推进并更新目标。
> 可选的后台自动推进/轮次与时长预算/连续错误与无进展熔断见
> [`docs/goal-v2.md`](goal-v2.md)（每次目标独立开关，默认关闭）。

## 状态机

```mermaid
stateDiagram-v2
    [*] --> PURSUING: goal_create / POST /api/goals
    PURSUING --> PAUSED: 暂停
    PURSUING --> BLOCKED: 受阻
    PAUSED --> PURSUING: 继续
    BLOCKED --> PURSUING: 继续
    PURSUING --> ACHIEVED: 达成（终态）
    PURSUING --> ABANDONED: 放弃（终态）
    PAUSED --> ABANDONED: 放弃
    BLOCKED --> ABANDONED: 放弃
    ACHIEVED --> [*]: goal_clear / DELETE
    ABANDONED --> [*]: goal_clear / DELETE
```

- 只有 `PURSUING` 能直接达成；`PAUSED/BLOCKED` 先恢复。
- `ACHIEVED/ABANDONED` 为终态，只能清除；清除后可新建。
- 同一状态可重复更新（改进度/下一步），不算非法转移。

## 数据模型

`Goal`（`free-harness-app/.../app/goal/Goal.java`）：

| 字段 | 说明 |
|---|---|
| `id` | `g-<uuid>` |
| `sessionId` | 所属会话 |
| `objective` | 目标（<=2000 字符） |
| `successCriteria` | 成功标准/验收条件（可选） |
| `status` | `pursuing/paused/blocked/achieved/abandoned` |
| `progress` | 当前进度摘要 |
| `nextStep` | 下一步 |
| `lastResult` | 最近结果/证据 |
| `statusReason` | 状态说明（暂停/受阻/达成原因） |
| `createdAt/updatedAt` | epoch ms |
| `version` | 每次更新 +1 |

## 工具

`GoalAbility`（chat 能力池 `goal`）：

| 工具 | 读/写 | 说明 |
|---|---|---|
| `goal_get` | 只读 | 当前目标 JSON；无目标返回一句说明 |
| `goal_create` | 写 | `objective` 必填，`success_criteria` 可选；已存在目标报错 |
| `goal_update` | 写 | `status/progress/next_step/last_result/reason` 至少一个 |
| `goal_clear` | 写 | 清除任意状态目标 |

审批：`GoalAbility.autoAllow` 放行 `goal_*`（只写本会话目标元数据），
避免每轮目标更新都弹审批；但：

- 用户 `permissions.json` 的显式 **DENY/ASK** 仍然先裁决；
- 会话 `READONLY` 模式仍拒绝写目标；
- 不存在“自动绕过审批”的通用后门。

## Prompt 注入

`ChatAgent` 在 system 尾部加 `goal` 段（order=85，位于 watchlist-intent 之后、
memory 之前）：

```
## 当前会话目标
目标：...
状态：pursuing（推进中）
成功标准：...
当前进度：...
下一步：...
推进要求：...
```

- 无目标时该段不注入；
- 目标变更后下一轮才变化，平时逐字节稳定（不影响普通对话前缀缓存）；
- 静态会话规则里提示模型：长期/多步目标用 `goal_create`，推进后用
  `goal_update`，达成/受阻时更新状态，不要重复建目标。

## API

```http
GET /api/goals?sessionId=sess_x&userId=local&accountId=default
```

`200 {sessionId, goal: {...}|null}`。

```http
POST /api/goals
{"sessionId":"sess_x","objective":"完成估值研究","successCriteria":"三档估值",
 "userId":"local","accountId":"default"}
```

`201 {sessionId, goal}`；已有目标 409；目标为空/超长 400。

```http
POST /api/goals/update
{"sessionId":"sess_x","status":"paused","progress":"读完财报",
 "nextStep":"补一致预期","reason":"等用户确认"}
```

`200 {sessionId, goal}`；无目标 404；非法转移/终态修改/空补丁 409/400。

```http
DELETE /api/goals?sessionId=sess_x&userId=local&accountId=default
```

`200 {sessionId, cleared}`。

所有端点复用会话归属/账户校验；`sessionId` 为空时回落到当前会话。

## 前端

`ChatPanel` 在消息区与输入框之间显示目标条：

- `🎯 目标` + 状态标签（进行中/已暂停/受阻/已达成/已放弃）；
- 进度、下一步；
- `推进`（进行中时）：发一条「继续推进当前目标…」的普通消息，仍走准入/停止/历史；
- `暂停/继续`（调用 `/api/goals/update`）；
- `清除`（DELETE，确认后清空）。

目标由模型工具创建/更新后，SSE result 或审批恢复会重新拉取；切会话/账号时
自动重新加载。没有目标时不显示。

## 存储

`sessions/goals/{sessionId}.json`（用户级数据根；原子写）：

- 与对话历史同根，`clearSession` 删除会话时一并清除；
- 无持久化配置（测试 `chat.session.persist=false`）时只驻内存；
- 单文件损坏只影响该会话目标，读取失败按“无目标”继续，不阻断对话。

## 边界与后续

- **不自动推进**：没有后台调度器；用户不继续提问，目标就停在那里。
- **完成靠模型声明**：`achieved` 不跑验证器/证据闸门；用户可通过 `progress`/
  `lastResult` 检查，必要时暂停/清除。
- **单会话单目标**：多目标需要拆会话或后续扩多槽。
- **不跨会话**：目标绑定当前会话，不随用户/账户漂移。
- **后续层**：自动轮次调度、Token/时长/轮次预算、验证器（命令/测试通过）、
  跨会话目标列表与通知。
