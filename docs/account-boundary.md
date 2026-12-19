# 账户 / 会话边界（D2d-2）

free-harness 是**单用户本地投研平台**，不是多租户系统；这里的 `account` 是投资账户，
不是 tenant。边界目标是防止同一用户切换账户时串读/串写，而不是做登录或租户隔离。

## 隔离矩阵

| 维度 | 归属 | 说明 |
|---|---|---|
| 投资账户 | `accountId` | 现金、持仓、成交、账户自选、组合执行 |
| 对话会话 | `userId + accountId + sessionId` | chat 历史、诊断入口、审批、目标、Loop、通知 |
| 用户画像 | `userId` | 同一用户跨账户共享（产品语义，不是账户泄漏） |
| 文档/附件 | `userId`/owner | 同一用户跨账户共享；附件路径按用户 root |
| 行情/财务/新闻/公共知识库 | 平台级 | 不按账户隔离 |
| 诊断历史/回测 | 研究数据 | 按股票/运行记录，不按账户隔离 |

## 已验证边界

`AccountBoundaryPhaseD2d2Test` 覆盖：

- `ChatSessionStore`：同 userId 下不同 account 的 currentSession、sessionAccount、
  `useSession`、search、rename 不串
- HTTP：跨账户访问 history / rename / export / goals / notices / approvals / status
  返回 404；同账户正常
- `AccountStore`：watchlist、holdings、trades、cash 按 account 隔离；
  更新/删除不串
- `PortfolioAbility.portfolio_risk` 使用当前 account 参数，不串上一个请求
- profile 按 userId 隔离；公共股票索引可跨账户读取

user 级共享的 documents/attachments、公共行情/诊断历史不在本次逐一断言范围内；
它们是产品语义上的平台/用户级数据，后续 D2d-3 再做文件边界测试。

当前 characterization **未发现产品串账户**，因此 D2d-2 不修改产品代码。

## 边界

- `userId/accountId` 是会话归属标签，不是认证凭证；本项目是单用户本地平台，不引入 tenant、RLS、用户注册/登录。
- 认证/网络边界：loopback 请求信任本机 OS 用户边界（免 token）；非 loopback 来源访问全部 `/api/**` 由全局 `ApiAuthFilter` 校验 `Authorization: Bearer <HARNESS_ADMIN_TOKEN>`（env / `-D` / `config.json`）。非 loopback 绑定未配置 token 时启动 fail-fast（关闭容器并抛错），不允许以开放 API 运行。
- 不把公共行情/诊断历史强行按账户切分。
