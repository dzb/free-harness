# API 版本化指南

> 版本: v0.0.10  
> 当前 API 版本: v1

---

## 🎯 版本化策略

### URL 路径版本化
```
/api/analysis/{code}       # 最新版 (当前指向 v1)
/api/v1/analysis/{code}    # 显式 v1
/api/v2/analysis/{code}    # 未来 v2
```

**优点**:
- 简单直观
- 易于路由
- 缓存友好
- 客户端明确知道版本

---

## 📋 兼容性规则

### 破坏性变更 (需要新版本)
- ❌ 删除/重命名字段
- ❌ 更改字段类型
- ❌ 添加必需参数
- ❌ 更改响应结构
- ❌ 更改 HTTP 方法

### 非破坏性变更 (可在现有版本)
- ✅ 添加可选参数
- ✅ 添加新字段到响应
- ✅ 添加新端点
- ✅ Bug 修复
- ✅ 性能优化

---

## 🔄 版本生命周期

```
v1 发布 (2026-07)
    ↓
v2 开发 (2026-09)
    ↓
v2 发布 + v1 标记弃用 (2026-12)
    ↓
支持双版本 (6个月)
    ↓
v1 下线 (2027-06)
```

### 时间线
- **当前活跃**: v1
- **弃用期**: 最少 6 个月
- **下线前**: 提前 3 个月通知

---

## 📖 迁移指南模板

### 从 v1 迁移到 v2 (示例)

#### 1. 诊断接口变更
**v1**:
```json
GET /api/v1/analysis/600519

Response:
{
  "decision": "买入",
  "summary": "..."
}
```

**v2**:
```json
GET /api/v2/analysis/600519

Response:
{
  "action": {
    "type": "BUY",
    "confidence": 0.85
  },
  "analysis": {
    "summary": "...",
    "reasoning": "..."
  }
}
```

**迁移步骤**:
```typescript
// Before (v1)
const result = await fetch('/api/analysis/600519')
const { decision, summary } = await result.json()

// After (v2)
const result = await fetch('/api/v2/analysis/600519')
const { action, analysis } = await result.json()
const decision = action.type === 'BUY' ? '买入' : '...'
const summary = analysis.summary
```

---

## 🛠️ 实施方案

### 1. 注册路由时同时注册版本化路由
```java
// AppModule.java
var routes = binder.contribute(Route.class);

// Latest (current v1)
routes.add(Route.get("/api/analysis/{code}", AnalysisHandler.class));

// Explicit v1
routes.add(Route.get("/api/v1/analysis/{code}", AnalysisHandler.class));

// Future v2 (when ready)
// routes.add(Route.get("/api/v2/analysis/{code}", AnalysisV2Handler.class));
// Then update latest to point to v2
```

### 2. 添加版本检查中间件 (可选)
```java
public class ApiVersionFilter implements HttpFilter {
    @Override
    public void filter(HttpContext ctx, FilterChain chain) {
        String path = ctx.path();
        String version = extractVersion(path);
        
        if (version != null && !ApiVersioning.isSupported(version)) {
            ctx.sendJson(410, Map.of(
                "error", "VERSION_NOT_SUPPORTED",
                "message", "API version " + version + " is no longer supported"
            ));
            return;
        }
        
        String deprecation = ApiVersioning.getDeprecationNotice(version);
        if (deprecation != null) {
            ctx.setHeader("X-API-Deprecation", deprecation);
        }
        
        chain.next();
    }
}
```

### 3. 响应头标识
```http
GET /api/v1/analysis/600519

Response:
HTTP/1.1 200 OK
X-API-Version: v1
X-API-Deprecation: API v1 will be sunset on 2027-06-01
```

---

## 📝 OpenAPI 版本化

### openapi-v1.yaml
```yaml
openapi: 3.0.3
info:
  title: Freeway Agent API
  version: 1.0.0
servers:
  - url: http://localhost:8080/api/v1
```

### openapi-v2.yaml (未来)
```yaml
openapi: 3.0.3
info:
  title: Freeway Agent API
  version: 2.0.0
servers:
  - url: http://localhost:8080/api/v2
```

---

## ⚠️ 注意事项

### 1. 不推荐的版本化方式
- ❌ Header 版本化 (Accept: application/vnd.api.v1+json)
  - 不利于缓存
  - 客户端容易忘记设置
  
- ❌ Query 参数版本化 (/api/analysis?version=v1)
  - 容易被忽略
  - 不够明确

### 2. 向后兼容优先
- 尽量避免破坏性变更
- 优先使用可选字段
- 保持旧字段别名

### 3. 文档同步
- 每个版本独立文档
- 清晰标注弃用信息
- 提供迁移指南

---

## 🎯 当前状态

**API v1**: ✅ 活跃  
**API v2**: ⏳ 未计划

### v1 端点列表
```
GET  /api/analysis/{code}
GET  /api/analysis/{code}/stream
GET  /api/quotes
GET  /api/quotes/{code}
GET  /api/chat
GET  /api/watchlist
POST /api/watchlist
DEL  /api/watchlist/{code}
GET  /api/portfolio
GET  /api/health
GET  /api/metrics
```

---

## 📚 参考资源

- [RESTful API Versioning](https://restfulapi.net/versioning/)
- [Semantic Versioning](https://semver.org/)
- [API Evolution Best Practices](https://www.oreilly.com/library/view/api-design-patterns/9781617295850/)

---

**准备就绪，随时可以引入 v2！**
