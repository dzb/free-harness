# Add MDC context display in log formatters

## Summary

This PR adds support for displaying SLF4J MDC (Mapped Diagnostic Context) in Freeway's JUL log formatters, enabling full-chain tracing across log statements.

## Motivation

When building distributed systems or complex applications with multiple concurrent workflows (like virtual thread pools), it's essential to trace a single request/operation across all log statements. MDC provides this capability, but it's only useful if the context is actually displayed in the logs.

**Current behavior** (without MDC display):
```
2026-07-05 15:30:45.123 INFO  [vthread-42] c.j.a.a.AnalyseGraph - Starting diagnosis
2026-07-05 15:30:48.456 INFO  [vthread-87] c.j.a.a.MarketAnalyst - Technical analysis complete
```

**Problem**: No way to know which diagnosis each log belongs to when multiple run concurrently.

**New behavior** (with MDC display):
```
2026-07-05 15:30:45.123 INFO  [vthread-42] c.j.a.a.AnalyseGraph [code=600519 diagId=abc-123] - Starting diagnosis
2026-07-05 15:30:48.456 INFO  [vthread-87] c.j.a.a.MarketAnalyst [code=600519 diagId=abc-123] - Technical analysis complete
```

Now it's clear both logs belong to the same diagnosis operation.

## Changes

### 1. FormatConfig enhancement
Added `showMDC` field to control MDC display:
```java
record FormatConfig(
    DateTimeFormatter timestamp,
    int levelWidth,
    boolean useColor,
    boolean abbreviateLogger,
    boolean showMDC  // ✨ new
)
```

### 2. New formatMDC() method
Implemented in `JULLogFormatterSupport`:
- Retrieves MDC context via `org.slf4j.MDC.getCopyOfContextMap()`
- Formats as `[key=value key2=value2]`
- Prioritizes common keys: `code`, `market`, `diagId`
- Other keys displayed alphabetically
- Uses DIM color (gray) for subtle display
- Gracefully handles empty or unavailable MDC

### 3. Configuration support
Added system property control:
```bash
# Enabled by default
java -jar app.jar

# Explicitly disable
java -Dfreeway.log.mdc=false -jar app.jar

# Environment variable also supported
FREEWAY_LOG_MDC=false java -jar app.jar
```

### 4. Updated formatters
- `JULConsoleFormatter`: added `detectShowMDC()` method
- `JULFileFormatter`: updated to pass `showMDC=true`
- Both formatters now display MDC context after logger name

## Features

✅ **Backward compatible** - MDC display enabled by default, but gracefully degrades when MDC is empty  
✅ **Configurable** - Can be disabled via `-Dfreeway.log.mdc=false`  
✅ **Priority display** - Common keys (code, market, diagId) shown first  
✅ **Exception safe** - MDC access failures are silently ignored  
✅ **Color aware** - MDC displayed in DIM color when colors enabled  
✅ **Zero dependencies** - Uses existing SLF4J API already in freeway-commons

## Example Usage

```java
import org.slf4j.MDC;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DiagnosisService {
    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisService.class);
    
    public void diagnose(String code, String market) {
        // Set MDC context
        MDC.put("code", code);
        MDC.put("market", market);
        MDC.put("diagId", UUID.randomUUID().toString().substring(0, 8));
        
        try {
            LOG.info("Starting diagnosis");
            // ... 24 nodes of DAG execution
            // All logs will show [code=600519 market=CN diagId=abc-123]
            LOG.info("Diagnosis complete");
        } finally {
            MDC.clear(); // Important: clean up to avoid leaking to thread pool
        }
    }
}
```

**Output**:
```
15:30:45.123 INFO  [vthread-42] DiagnosisService [code=600519 market=CN diagId=abc-123] - Starting diagnosis
15:30:47.456 INFO  [vthread-42] TechnicalAnalyst [code=600519 market=CN diagId=abc-123] - MA analysis done
15:30:49.789 INFO  [vthread-42] DiagnosisService [code=600519 market=CN diagId=abc-123] - Diagnosis complete
```

## Testing

Manual testing performed:
1. ✅ MDC context displays correctly in console logs
2. ✅ MDC context displays correctly in file logs
3. ✅ Empty MDC doesn't affect log format
4. ✅ Priority keys (code, market, diagId) display first
5. ✅ Other keys display alphabetically
6. ✅ `-Dfreeway.log.mdc=false` disables display
7. ✅ Colors work correctly (DIM for MDC)
8. ✅ No exceptions when MDC unavailable

## Checklist

- [x] Changes compile successfully
- [x] Backward compatible (no breaking changes)
- [x] Configuration documented (system property)
- [x] Exception safe implementation
- [x] Follows existing code style
- [ ] Unit tests added (TODO if requested)

## Related

This enhancement complements Freeway's existing logging features:
- Works with existing `JULMDCAdapter` (already in freeway-commons)
- Compatible with existing color detection
- Integrates with existing log configuration system
- Follows the same pattern as existing formatters

## Notes

- MDC is a ThreadLocal construct, so it's automatically isolated per virtual thread
- The formatMDC() method is designed to be fast (no complex operations)
- Falls back gracefully when SLF4J MDC is not available
- Default enabled for better out-of-box experience, but respects user preference

---

🤖 Co-Authored-By: Claude Fable 5 <noreply@anthropic.com>
