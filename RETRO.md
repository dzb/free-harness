# 协作复盘：用户纠正项

| 我的输出 | 用户纠正 | 归因 | 下次开头说这句话 |
|---------|---------|------|----------------|
| 把 aigu 叫"SQLite 分支"，想删它的代码 | "aigu 是新选股评分策略，恰好用了 SQLite，不要合入 main" | **信息不够**：我只看到代码 diff 里 aigu 改动了 SQLite 文件，没意识到它是独立策略分支 | "aigu 分支是独立的新评分策略实验，SQLite 只是它顺带用的，不要碰" |
| 说 aigu 策略没影响 main | "CounterStrikeDetector 已经在参与打分了" | **判断有误**：我 grep 了引用但没深追调用链（ScoringSignalProvider → CounterStrikeDetector） | "两个分支已有代码交叉，帮我标出来哪些文件是 aigu 带进来的" |
| 对 topN/holdCount 是否分离反复确认 | "已经分离了，topN 是展示维度，holdCount 是策略维度" | **判断有误**：我看到了 TradeParams 里的两个字段，但没确认策略代码是否真的用了 holdCount 而非 topN | "TradeParams 里 topN 和 holdCount 的定义已经是分开的" |
| 绑 MaGoldenCrossScreener 用具体类 | "绑定应该加 id 标识" | **判断有误**：我选了最简单的绑定方式，但忽略了"以后会有多个选股器"的扩展需求 | "IoC 绑定一律走接口+id，不要绑具体类" |
| 想把数据目录从 ~/.freeway-agent 改为 ~/.jujin-agent | "不改" | **判断有误**：我为了"命名一致"过度工程，实际数据目录和工程名不需要强绑定 | "数据目录 ~/.freeway-agent 不要动" |
| 建议删掉 StockScreener 接口（只有一个实现） | "保留接口" | **判断有误**：我用"当前只有一个实现"来否定抽象价值，忽略了未来扩展 | "接口保留，面向接口编程" |
| 工程命名层次混乱 | "Agent 叫 freeway-agent，目录用 jujin-agent-*，package 用 com.jujin.agent" | **信息不够**：命名有多种可能，用户有明确的三层分法但我不知道 | "命名三层：产品名 freeway-agent / Maven artifact jujin-agent-* / package com.jujin.agent" |
| market/ 归类为"缓存可重拉" | "付费数据源不可重拉，market 是持久资产" | **信息不够**：我不知道数据源有付费限速的，按普通免费 API 的假设行事 | "market/ 下的数据来自付费源+限速，必须视为持久资产，不能轻易清理" |
| diagnosis/memory 放在 outputs/ | "反思记忆是 Agent 自我迭代的基础，必须持久化在 store/" | **判断有误**：我只按"是不是生成物"分类，没理解 memory 的业务含义——它是持续学习的数据，不是一次输出 | "diagnosis/memory 是 Agent 学习记忆，属于持久核心资产" |
| 想把 K 线 MA 指标存进二进制文件 | 实际问题是 Baidu parse 炸了（`--` 变 BigDecimal） | **判断有误**：我只看了 K 线存储层就下结论，没先查数据采集链路上的实际报错日志 | "先看日志里的 WARN/ERROR，再判断根因，不要猜" |
| 反复尝试 `mvn exec:java` 但新代码不生效 | "必须 mvn install 再 java -jar" | **判断有误**：我不知道 exec:java 用 Maven 本地仓库 jar 而非 target/classes | "用 java -jar 启动，不要用 exec:java" |
| 多次提议拆 Fa.java / DataHandlers.java | "ROI 不大，不要拆" | **判断有误**：我把"文件大"等同于"需要拆"，没考虑改动的连锁影响（路由注册、import、测试） | "大文件不急着拆，改动面太大" |
| 想删 ChatAgent 的 TODO 空方法 | "那不是死代码，删了路由会断" | **判断有误**：我把 TODO 标记当垃圾，没意识到它们返回的是合法的降级响应，删了会让 switch 分支抛异常 | "ChatAgent 的 TODO 方法返回降级文案，是合法的路由处理，不要删" |
| 审计时列"H2 注释残留" | "现在就是 H2，注释是对的" | **信息不够**：我审计时处于 SQLite→H2 回退的中间态，搞混了当前状态 | "当前数据库是 H2，之前的 SQLite 已经全部回退干净了" |
| 回测数据覆盖从 2025-10 开始 | "为什么不是 2025-01？" | **判断有误**：我看到文件名带 2025-10 就下结论，没验证是旧文件残留还是实际限制 | "回测结果文件的时间戳可能不反映实际请求的日期范围" |

## 总结

16 条纠正中：**信息不够 5 条，判断有误 11 条**。

如果下次会话开头你说这几句话，我能避开 80% 的问题：

> 当前 main 分支是 H2 数据库。aigu 分支是独立的新评分策略实验，不要碰。工程命名三层：产品名 free-harness、Maven artifact free-harness-*（2026-09 起由 free-agent-* 改名）、package com.jujin.harness（2026-09 起由 com.jujin.agent 改名）。数据目录 ~/.free-harness（2026-09 起由 ~/.free-agent 迁移；此前用户曾明确不改，后改主意）。market/ 是付费持久资产。IoC 绑定走接口+id。用 java -jar 启动不要用 exec:java。先查日志再定位问题。大文件不拆。改完编译+install 再重启验证。
