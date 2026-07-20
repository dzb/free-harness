# 配置管理指南

> 适用版本: freeway-agent v0.0.10+

---

## 配置优先级

从低到高：

1. `~/.freeway-agent/config.json` (最低优先级)
2. `application.properties` / `application.json`
3. `application-{profile}.*` (profile文件)
4. `FREEWAY_*` 环境变量
5. 系统属性 (`-Dkey=value`)
6. CLI 参数 (`--key=value`) (最高优先级)

**示例**: 如果 `config.json` 中设置 `llm.apiKey=abc`，但环境变量 `LLM_API_KEY=xyz`，则最终使用 `xyz`。

---

## 配置文件示例

创建 `~/.freeway-agent/config.json`:

```json
{
  "llm.apiKey": "sk-your-api-key",
  "llm.baseUrl": "https://api.deepseek.com/v1",
  "llm.fastModel": "deepseek-v4-flash",
  "llm.deepModel": "deepseek-v4-pro",

  "diagnosis.debateRounds": "3",
  "diagnosis.riskRounds": "2",
  "diagnosis.defaultMode": "full",

  "profile.investStyle": "valueContrarian",
  "profile.capital": "500000",
  "profile.maxPositionPct": "20",

  "notify.webhookUrl": "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=xxx"
}
```

---

## 代码中使用

### 1. 初始化 (AppModule已自动完成)

```java
// AppModule.java 已注册 RuntimeHook
Config.init(container.get(AppConfig.class));
```

### 2. 读取配置

```java
// 字符串
String baseUrl = Config.getLlmBaseUrl();

// 整数
int rounds = Config.getDiagnosisDebateRounds();

// 布尔值
boolean enabled = Config.isInfowayEnabled();

// 带默认值
String custom = Config.get("my.custom.key", "defaultValue");
```

### 3. 常用配置方法

| 方法 | 说明 | 默认值 |
|------|------|--------|
| `resolveApiKey()` | LLM API密钥 | null |
| `getLlmBaseUrl()` | LLM API地址 | deepseek |
| `getLlmFastModel()` | 快速模型 | deepseek-v4-flash |
| `getLlmDeepModel()` | 深度模型 | deepseek-v4-pro |
| `getDiagnosisDebateRounds()` | 辩论轮数 | 3 |
| `getDiagnosisRiskRounds()` | 风险辩论轮数 | 2 |
| `getInvestStyle()` | 投资风格 | valueContrarian |
| `getNotifyWebhookUrl()` | 通知Webhook | null |
| `isInfowayEnabled()` | Infoway启用状态 | false |

---

## 环境变量映射

| config.json | 环境变量 | 说明 |
|-------------|---------|------|
| `llm.apiKey` | `LLM_API_KEY` | LLM API密钥 |
| `llm.baseUrl` | `LLM_BASE_URL` | LLM API地址 |
| `llm.fastModel` | `LLM_FAST_MODEL` | 快速模型名 |
| `llm.deepModel` | `LLM_DEEP_MODEL` | 深度模型名 |
| `diagnosis.debateRounds` | `DIAGNOSIS_DEBATE_ROUNDS` | 辩论轮数 |
| `diagnosis.riskRounds` | `DIAGNOSIS_RISK_ROUNDS` | 风险辩论轮数 |
| `profile.investStyle` | `AGENT_INVEST_STYLE` | 投资风格 |
| `notify.webhookUrl` | `NOTIFY_WEBHOOK_URL` | 企业微信Webhook |
| `infoway.apiKey` | `INFOWAY_API_KEY` | Infoway API密钥 |

---

## 常见场景

### 场景1: 本地开发

```bash
# 创建 ~/.freeway-agent/config.json
{
  "llm.apiKey": "sk-dev-key",
  "diagnosis.debateRounds": "1"
}

# 启动服务
mvn exec:java
```

### 场景2: 生产环境

```bash
# 使用环境变量覆盖
export LLM_API_KEY=sk-prod-key
export DIAGNOSIS_DEBATE_ROUNDS=3
java -jar freeway-agent.jar
```

### 场景3: 临时测试

```bash
# 使用系统属性
java -Dllm.apiKey=sk-test-key \
     -Ddiagnosis.debateRounds=1 \
     -jar freeway-agent.jar
```

---

## 迁移指南

### 从旧版迁移 (v0.0.9 → v0.0.10)

**Before**:
```java
String apiKey = System.getenv("LLM_API_KEY");
int rounds = Integer.parseInt(
    System.getProperty("DIAGNOSIS_DEBATE_ROUNDS", "3")
);
```

**After**:
```java
String apiKey = Config.resolveApiKey();
int rounds = Config.getDiagnosisDebateRounds();
```

**收益**:
- 统一配置源，优先级清晰
- 类型安全 (getInt/getBoolean)
- 默认值内置，代码更简洁

---

## 故障排查

### 问题1: LLM API密钥未找到

**症状**: 日志显示 `LLM API key not configured`

**解决**:
```bash
# 方法1: 配置文件
echo '{"llm.apiKey":"sk-xxx"}' > ~/.freeway-agent/config.json

# 方法2: 环境变量
export LLM_API_KEY=sk-xxx

# 方法3: 系统属性
java -Dllm.apiKey=sk-xxx -jar ...
```

### 问题2: 配置不生效

**检查优先级**:
```bash
# 环境变量会覆盖 config.json
env | grep LLM_
env | grep DIAGNOSIS_

# 清除环境变量后再测试
unset LLM_API_KEY
```

### 问题3: 查看已加载配置

```bash
# 访问 metrics 端点
curl http://localhost:8080/api/metrics
```

---

## 最佳实践

1. **敏感信息不入库** — API密钥使用环境变量或config.json (不提交git)
2. **生产用环境变量** — 便于CI/CD自动注入
3. **开发用config.json** — 本地调试方便
4. **测试用系统属性** — 单元测试临时覆盖

---

## 参考

- `AgentConfigLoader.java` — 配置加载逻辑
- `Config.java` — 统一配置访问器
- `config.json.example` — 配置模板
