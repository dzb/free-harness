# Freeway 能力验证报告

> 验证日期: 2026-07-05  
> 目标: 确认 Freeway 内置能力是否可替代外部依赖 (Caffeine)

---

## ✅ 验证结果总结

| 组件 | Freeway 能力 | 是否满足需求 | 结论 |
|------|-------------|-------------|------|
| **EventBus** | ✅ 完整 | ✅ 是 | 可替代自定义事件系统 |
| **ScopedCache** | ⚠️ 受限 | ❌ 否 | 不适合全局+TTL场景 |
| **Scoping** | ⚠️ 受限 | ❌ 否 | 仅接口，无内置实现 |

---

## 📊 详细能力分析

### 1. EventBus — ✅ 完全满足

#### API 分析
```java
public final class EventBus {
    // 同步发布
    public <E> void publish(E event);
    public void publish(String topic, Object payload);
    
    // 异步发布
    public <E> void publishAsync(E event);
    public void publishAsync(String topic, Object payload);
    
    // 订阅
    public <E> Subscription<E> subscribe(Class<E> eventType, Consumer<E> handler);
    public Subscription<Object> subscribe(String topic, Consumer<Object> handler);
    
    // 取消订阅
    public void unsubscribe(Subscription<?> sub);
    
    // 自定义异步执行器
    public void setAsyncExecutor(Executor executor);
}
```

#### 项目中已在使用
```java
// AppModule.java:59 — 订阅 AgentEvent
c.get(EventBus.class).subscribe(AgentEvent.class, event -> {
    String sse = event.toSse();
    for (var emitter : CONNECTED) {
        emitter.send(sse);
    }
});
```

#### ✅ 评估结论
**完全满足 MetricsCollector 需求**:
- ✅ 支持类型安全的事件订阅
- ✅ 支持异步发布 (避免阻塞业务逻辑)
- ✅ 已在项目中成熟使用
- ✅ 零额外依赖

**推荐使用场景**:
1. 缓存命中/未命中事件
2. 数据源延迟统计
3. 诊断成功/失败事件
4. LLM token 使用统计

---

### 2. ScopedCache — ❌ 不满足全局+TTL需求

#### API 分析
```java
public final class ScopedCache {
    // 静态方法，基于 ScopedValue (JDK 21+)
    public static boolean isActive();
    public static Session currentSession();
    
    // 在 scope 内执行
    public static void within(Runnable r);
    public static <T> T within(Supplier<T> s);
    public static <T> T within(Function<Session, T> f);
    
    // 获取缓存值
    public static <V> V get(Object key, Supplier<V> valueLoader);
    
    // 清理回调
    public static void onClose(Consumer<Object> cleanup);
}
```

#### ❌ 局限性
1. **基于 ScopedValue** — 只能在 `within()` 块内使用
2. **无全局状态** — 每个 scope 独立，无法跨请求共享
3. **无 TTL 支持** — 生命周期由 scope 边界决定，无时间过期
4. **无容量限制** — 无 LRU/LFU 驱逐策略

#### 适用场景
```java
// ✅ 适合: 单次请求内的缓存 (Request Scoped)
ScopedCache.within(() -> {
    var user = ScopedCache.get("currentUser", () -> loadUser());
    var perms = ScopedCache.get("permissions", () -> loadPerms());
    // 请求结束后自动清理
});

// ❌ 不适合: 全局跨请求的缓存 (Application Scoped + TTL)
// searchCache 需要在多次诊断间共享，且需要30分钟TTL
```

#### ✅ 评估结论
**不适合 LocalDataStore.searchCache**:
- ❌ searchCache 需要跨诊断共享 (全局状态)
- ❌ 需要 TTL (投资风格相关: 8-30分钟)
- ❌ 需要容量限制 (防止 OOM)

**ScopedCache 适合的场景**:
- DataSession (单次诊断内的缓存) ← 但项目已自己实现了
- HTTP 请求级别的临时缓存

---

### 3. Scoping — ❌ 仅接口定义

#### API 分析
```java
public interface Scoping {
    <T> T within(Supplier<T> supplier);
}
```

#### ❌ 局限性
- 仅接口，无内置实现
- 需要自己实现具体的 Scoping 策略
- 不提供缓存能力，只是抽象了"作用域"概念

---

## 🎯 最终建议

### 建议 1: 引入 Caffeine (推荐)
**理由**:
- ScopedCache 不支持全局+TTL语义
- Caffeine 是行业标准，成熟稳定
- 功能完备: TTL、容量限制、LRU、统计

**实施**:
```xml
<!-- freeway-agent-backend/pom.xml -->
<dependency>
    <groupId>com.github.ben-manes.caffeine</groupId>
    <artifactId>caffeine</artifactId>
    <version>3.1.8</version>
</dependency>
```

```java
// LocalDataStore.java
private final Cache<String, SearchEntry> searchCache = Caffeine.newBuilder()
    .maximumSize(10_000)
    .expireAfterWrite(Duration.ofMinutes(30))
    .recordStats()  // 配合 MetricsCollector
    .build();
```

---

### 建议 2: 使用 EventBus 实现 MetricsCollector (推荐)
**理由**:
- EventBus 已在项目中使用，零学习成本
- 解耦指标收集与业务逻辑
- 支持异步发布，不阻塞主流程

**实施**:
```java
// 1. 定义事件
sealed interface MetricEvent {
    record CacheHit(String key) implements MetricEvent {}
    record CacheMiss(String key) implements MetricEvent {}
    record AdapterLatency(String adapter, long ms) implements MetricEvent {}
}

// 2. MetricsCollector 订阅
@Inject
public MetricsCollector(EventBus bus) {
    bus.subscribe(MetricEvent.CacheHit.class, e -> cacheHits.increment());
    bus.subscribe(MetricEvent.CacheMiss.class, e -> cacheMisses.increment());
}

// 3. 业务代码发布事件
var entry = searchCache.getIfPresent(key);
if (entry != null) {
    eventBus.publishAsync(new MetricEvent.CacheHit(key));
} else {
    eventBus.publishAsync(new MetricEvent.CacheMiss(key));
}
```

---

### 建议 3: HealthCheck 使用 Freeway 贡献模式 (推荐)
**理由**:
- 已有基础设施 (`/health` 端点)
- 模块化注册，易扩展

**实施**:
```java
// DataModule.java
b.contribute(HealthCheck.class).add("datasources", () -> {
    var result = new LinkedHashMap<String, Object>();
    var probes = Map.of(Market.CN, "600519", Market.US, "AAPL", Market.HK, "00700");
    
    for (var adapter : adapters.all()) {
        boolean ok = false;
        for (var market : adapter.markets()) {
            var code = probes.get(market);
            try {
                ok = !adapter.fetch(QUOTE, code, market).isEmpty();
                if (ok) break;
            } catch (Exception ignored) {}
        }
        result.put(adapter.name(), Map.of("status", ok ? "up" : "down"));
    }
    return result;
});
```

---

## 📝 更新后的 FOUNDATION_PLAN

### Phase 1 任务调整

| 任务 | 原方案 | 调整后方案 | 变更原因 |
|------|--------|-----------|---------|
| 任务1 | Caffeine | ✅ Caffeine | ScopedCache不支持全局+TTL |
| 任务6 | 自定义Metrics | ✅ EventBus + Metrics | 利用Freeway EventBus |
| 任务15 | 手写healthCheck | ✅ HealthCheck贡献 | 利用Freeway HealthCheck |

**其他任务保持不变**。

---

## 🎓 经验总结

### Freeway 能力边界清晰

1. **EventBus** ✅ — 生产级事件总线，直接使用
2. **ScopedCache** ⚠️ — 请求级缓存，不适合全局缓存
3. **HealthCheck** ✅ — 贡献式健康检查，直接使用
4. **ModuleEx/Extension** ✅ — 模块化架构核心

### 何时引入外部依赖

**优先 Freeway 内置** → 不满足才外部依赖

- ✅ EventBus 替代 Guava EventBus
- ✅ HealthCheck 替代自定义健康检查
- ❌ ScopedCache 无法替代 Caffeine (不同场景)

### 项目架构符合 Freeway 最佳实践

- ✅ ModuleEx 组合 (AppModule/DataModule/AnalysisModule)
- ✅ Extension<T> 贡献 (SourceAdapter/HealthCheck/Route)
- ✅ EventBus 事件驱动
- ✅ RuntimeHook 生命周期管理

---

## 🚀 下一步行动

1. ✅ **验证完成** — Freeway 能力边界已明确
2. ✅ **方案确定** — Caffeine + EventBus + HealthCheck
3. ⏭️ **开始执行** — Phase 1 任务1: 引入 Caffeine

**是否开始实施 Phase 1？**
