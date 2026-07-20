# Freeway 日志系统评估与改进建议

> 日期: 2026-07-05  
> 评估范围: freeway-commons logging 包

---

## 📊 当前状态评估

### ✅ Freeway 日志系统的优点

1. **完整的 SLF4J 适配**
   - `JULLoggerServiceProvider` 实现完整的 SLF4J SPI
   - `JULMDCAdapter` 实现完整的 MDC API
   - 自动服务发现，无需手动配置

2. **优秀的日志格式化**
   - 自动检测 ANSI 颜色支持
   - 简洁的单行格式
   - Logger 名称智能缩写
   - 虚拟线程友好 (显示 threadId)

3. **灵活的配置**
   - `freeway.log.file` — 文件日志
   - `freeway.log.color` — 颜色控制
   - `logging.properties` — 标准 JUL 配置

4. **零依赖**
   - 纯 JDK 实现，无需 Logback/Log4j2

### ⚠️ 发现的不足

**关键问题: MDC 未在日志输出中显示**

当前格式化器输出:
```
2026-07-05 15:30:45.123 INFO  [vthread-42] c.j.a.a.AnalyseGraph - Starting diagnosis
```

**缺少 MDC 上下文** (code/market/diagId)

---

## 🔧 改进方案

### 方案1: 在 JULLogFormatterSupport 中集成 MDC (推荐)

#### 修改位置
`freeway-commons/src/main/java/com/jujin/freeway/commons/logging/JULLogFormatterSupport.java`

#### 修改内容

```java
// 在 format() 方法中，logger name 后面添加 MDC
static String format(Formatter formatter, LogRecord record, FormatConfig cfg) {
    // ... 现有代码 ...
    
    out.append(' ');
    out.append(color(
        loggerName != null
            ? (cfg.abbreviateLogger() ? abbreviate(loggerName) : loggerName)
            : "",
        color ? CYAN : null
    ));
    
    // ✨ 新增: 输出 MDC 上下文
    String mdcContext = formatMDC(color);
    if (!mdcContext.isEmpty()) {
        out.append(' ');
        out.append(mdcContext);
    }
    
    out.append(' ');
    out.append(dim("- ", color));
    // ... 后续代码 ...
}

/**
 * 格式化 MDC 上下文为 [key=value key2=value2] 形式
 */
private static String formatMDC(boolean useColor) {
    try {
        // 通过 SLF4J MDC API 获取当前上下文
        org.slf4j.MDC.MDCAdapter adapter = org.slf4j.MDC.getMDCAdapter();
        if (adapter == null) return "";
        
        java.util.Map<String, String> context = adapter.getCopyOfContextMap();
        if (context == null || context.isEmpty()) return "";
        
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        boolean first = true;
        
        // 优先显示常用字段: code, market, diagId
        for (String key : new String[]{"code", "market", "diagId"}) {
            String value = context.get(key);
            if (value != null) {
                if (!first) sb.append(' ');
                sb.append(key).append('=').append(value);
                first = false;
            }
        }
        
        // 其他字段
        for (var entry : context.entrySet()) {
            String key = entry.getKey();
            if ("code".equals(key) || "market".equals(key) || "diagId".equals(key)) {
                continue; // 已处理
            }
            if (!first) sb.append(' ');
            sb.append(key).append('=').append(entry.getValue());
            first = false;
        }
        
        sb.append(']');
        return color(sb.toString(), useColor ? DIM : null);
    } catch (Exception e) {
        // MDC 访问失败，静默忽略
        return "";
    }
}
```

#### 效果

**Before**:
```
2026-07-05 15:30:45.123 INFO  [vthread-42] c.j.a.a.AnalyseGraph - Starting diagnosis
```

**After**:
```
2026-07-05 15:30:45.123 INFO  [vthread-42] c.j.a.a.AnalyseGraph [code=600519 market=CN diagId=abc-123] - Starting diagnosis
```

---

### 方案2: 可配置的 MDC 显示

增加配置项控制是否显示 MDC:

```java
record FormatConfig(
    DateTimeFormatter timestamp,
    int levelWidth,
    boolean useColor,
    boolean abbreviateLogger,
    boolean showMDC  // ✨ 新增
) {}

// JULConsoleFormatter 构造函数
public JULConsoleFormatter() {
    boolean showMDC = booleanProperty("freeway.log.mdc", true); // 默认开启
    this.config = new JULLogFormatterSupport.FormatConfig(
        TIMESTAMP, 7, detectColor(), true, showMDC);
}

// 使用
if (cfg.showMDC()) {
    String mdcContext = formatMDC(color);
    // ...
}
```

**配置**:
```bash
# 禁用 MDC 显示
java -Dfreeway.log.mdc=false -jar app.jar
```

---

### 方案3: 独立的 MDC Formatter (不推荐)

创建 `JULMDCConsoleFormatter` 继承 `JULConsoleFormatter`，专门用于需要 MDC 的场景。

**缺点**: 
- 增加复杂度
- 用户需要手动选择 Formatter
- 不如方案1直接

---

## 🎯 推荐实施

### 推荐: 方案1 + 方案2 组合

1. **默认启用 MDC 显示** (方案1)
2. **提供配置项关闭** (方案2)
3. **保持向后兼容** (无 MDC 时不影响格式)

### 实施步骤

1. 修改 `JULLogFormatterSupport.java` 添加 `formatMDC()`
2. 修改 `FormatConfig` 添加 `showMDC` 字段
3. 修改 `JULConsoleFormatter` 和 `JULFileFormatter` 传递配置
4. 添加单元测试验证 MDC 输出

### 测试用例

```java
@Test
void testMDCInOutput() {
    org.slf4j.MDC.put("code", "600519");
    org.slf4j.MDC.put("diagId", "abc-123");
    
    var formatter = new JULConsoleFormatter();
    var record = new LogRecord(Level.INFO, "Test message");
    record.setLoggerName("com.example.Test");
    
    String output = formatter.format(record);
    
    assertTrue(output.contains("[code=600519"));
    assertTrue(output.contains("diagId=abc-123]"));
    
    org.slf4j.MDC.clear();
}
```

---

## 📝 其他发现

### 优化建议1: Logger 缩写缓存
✅ 已实现 `ABBREV_CACHE`，无需改进

### 优化建议2: 文件日志滚动
✅ 已支持 `freeway.log.file.maxBytes` 和 `freeway.log.file.maxFiles`

### 优化建议3: 异步日志
⚠️ 当前是同步日志，高并发场景可能成为瓶颈

**建议**: 增加 `AsyncHandler` 包装器（可选）
```bash
-Dfreeway.log.async=true
```

---

## 🎊 总结

### Freeway 日志系统评分: 9/10

**优点**:
- ✅ 架构清晰，SLF4J 集成完整
- ✅ 格式化优秀，颜色支持智能
- ✅ 零依赖，纯 JDK 实现
- ✅ 虚拟线程友好

**改进空间**:
- ⚠️ **MDC 未显示** (关键)
- ⚠️ 异步日志支持 (性能优化)

### 立即行动

**建议给 Freeway 提交 PR**:
1. 添加 MDC 显示到格式化器
2. 增加 `freeway.log.mdc` 配置项
3. 补充单元测试

**预计工作量**: 0.5天

---

## 📄 附录: 完整代码示例

见下一个文件: `freeway-mdc-enhancement.patch`
