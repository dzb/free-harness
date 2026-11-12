# DataRouter 自动路由深化设计

> 状态：**R1 实施中**。膨胀周期第二条线。上游：assessment 五·补6（路由决策表）、
> agent-autonomy-design（心跳行动菜单依赖 request_collection）。

## 0. 现状与缺口

`DataRouterAbility` 两工具（resolve_data / request_collection），四行路由原则
**只写在 javadoc 注释里**，实现是 resolve_data 里的一段 if。缺口：

1. **建议与行动割裂**：resolve_data 说"需采集"→ agent 再调 request_collection →
   再等 → 再 resolve_data 验证。三步工具调用 + 一段空闲等待，一个"数据就绪"意图
   被拆成多轮
2. **路由视野只有一半**：K线+基本面在决策里；叙事性数据（News/FundFlow/Sector
   缓存——路由原则第三行"本地缓存 → 源 API"）不在视野
3. **新鲜度阈值硬编码分散**：resolve_data 里 3 天字面量 vs DataCollector 的
   stale 判定 vs DataReadinessChecker——三个真源
4. **collectOne 只回 K线**：基本面是否刷新了，调用方不知道

## 1. R1——路由决策表单一真源 + ensure_data 一体化

### 1.1 RoutingTable 服务（决策代码化，从 Ability 抽出）

```java
// market/service/DataRouter.java（服务，Ability 只是它的工具面壳）
public final class DataRouter {
    public enum Topic { KLINE, FUNDAMENTALS, NEWS, FUND_FLOW }
    public enum Status { LOCAL_HIT, STALE, MISSING }
    public enum Path { LOCAL, COLLECT, WEB_ONLY }

    public record Decision(Topic topic, Status status, Path path,
                           Optional<LocalDate> freshest, long localCount, String advice) {}

    /** 单 topic 决策——新鲜度阈值单一真源（与 DataCollector stale 同源 3 天）。 */
    public Decision decide(String code, Topic topic);

    /** 全 topic 决策（resolve_data 的数据源）。 */
    public List<Decision> decideAll(String code);

    /** ensure 核心：STALE/MISSING 且 path=COLLECT → 触发对应采集 → 复核 → before/after。 */
    public Decision ensure(String code, Topic topic) throws IOException;
}
```

采集分派：KLINE → `collector.collectOne(code)`；FUNDAMENTALS →
`fundamentalsRefresh.ensureFresh(code)`；NEWS/FUND_FLOW → 经由对应缓存属
**调度器批量域**（单码即时采集无现成入口，R2 处理）——R1 的 ensure 对这两类
只做决策不改状态（advice 指向批量采集）。

### 1.2 工具面重排

- **`ensure_data(code, topics?)` 新工具**（autoAllow 同 request_collection——幂等
  采集触发）：对每个 topic ensure → 返回 before/after 对比表。**一个"数据就绪"
  意图一次工具调用完成**（深化核心：从建议式到执行式）
- **`resolve_data` 保留**：改走 `decideAll`（决策只读版）——消双真源
- `request_collection` 保留（语义窄：只 K线；ensure_data 的 KLINE 分支同款）

### 1.3 消费方

- 心跳 digest 的 freshnessGaps 改走 `decideAll`（单一真源）
- ensure_data 进心跳行动菜单（data-router 组已在其 spec 内，自动生效）

## 2. R2——叙事性数据的单码采集入口

NEWS/FUND_FLOW 现状是全市场批量采集（调度器）。单码即时采集入口：

- NewsCache/FundFlowCache 的写入口确认（collector 哪个方法写它们）
- `DataCollector.collectNewsFor(code)` / `collectFundFlowFor(code)` 若不存在则新增
  （复用既有 client，单码维度）
- ensure 的 NEWS/FUND_FLOW 分支接通

## 3. R3——测试与审计

- RoutingTable 决策矩阵测试（LOCAL_HIT/STALE/MISSING × 4 topic）
- ensure 幂等测试（二次 ensure 无采集动作）
- 惯例全量审计一轮

## 4. 明确不做

- 实时报价（QUOTE_REALTIME）进路由——get_quote 本来就直连源 API，无本地态可路由
- 跨 topic 依赖编排（"K线新鲜才采集资金流"之类——各 topic 独立，采集器自身有限流护栏）
- web_search 自动兜底（叙事性数据缺失时 advice 指向 web_search，但不自动触发——
  那是 agent 的判断职责，路由只管结构化数据）
