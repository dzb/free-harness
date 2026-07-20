# Phase 4 任务18: ProfileGuidanceAgent - 实施计划

> 开始日期: 2026-07-05  
> 预计工作量: 1.5天  
> 状态: 🚀 启动中

---

## 🎯 任务目标

实现用户画像引导Agent，通过多轮对话收集用户投资偏好，生成个性化的投资者画像。

---

## 📋 功能需求

### 核心功能

**1. 风险承受能力评估**
- 保守型（Conservative）
- 稳健型（Balanced）
- 进取型（Aggressive）

**2. 投资期限设定**
- 短期（<1年）
- 中期（1-3年）
- 长期（>3年）

**3. 投资风格匹配**
- 价值投资（ValueContrarian）
- 成长投资（GrowthMomentum）
- 均衡配置（BalancedBlend）

**4. 资金规模设定**
- 总资金
- 单笔限额
- 风险预算

---

## 🏗️ 架构设计

### 数据模型

```java
/**
 * 用户投资者画像
 */
public record InvestorProfile(
    String userId,           // 用户ID（可选，默认"default"）
    RiskTolerance riskTolerance,  // 风险承受能力
    InvestmentHorizon horizon,    // 投资期限
    InvestmentStyle style,        // 投资风格
    BigDecimal totalCapital,      // 总资金
    BigDecimal maxSinglePosition, // 单笔最大投资
    LocalDateTime createdAt,
    LocalDateTime updatedAt
) {
    public enum RiskTolerance {
        CONSERVATIVE,  // 保守型
        BALANCED,      // 稳健型
        AGGRESSIVE     // 进取型
    }
    
    public enum InvestmentHorizon {
        SHORT_TERM,    // 短期 <1年
        MEDIUM_TERM,   // 中期 1-3年
        LONG_TERM      // 长期 >3年
    }
    
    public enum InvestmentStyle {
        VALUE,         // 价值投资
        GROWTH,        // 成长投资
        BALANCED       // 均衡配置
    }
}
```

### 引导流程

```
Step 1: 风险承受能力
问题: "您对投资风险的态度是？"
选项:
A. 保守型 - 追求稳定，不愿承受本金损失
B. 稳健型 - 接受适度风险，追求稳健增长
C. 进取型 - 追求高收益，能承受较大波动

Step 2: 投资期限
问题: "您的投资期限是？"
选项:
A. 短期（1年以内）- 快速获利
B. 中期（1-3年）- 稳健增长
C. 长期（3年以上）- 价值投资

Step 3: 投资风格匹配
（根据前两步自动推荐，用户可调整）
推荐逻辑:
- 保守 + 长期 → 价值投资
- 进取 + 短期 → 成长投资
- 稳健 + 中期 → 均衡配置

Step 4: 资金规模
问题: "您的投资资金规模？"
输入: 总资金（默认100万）
自动计算:
- 单笔限额 = 总资金 * 20%
- 风险预算 = 总资金 * 80%

Step 5: 确认与保存
展示完整画像，用户确认后保存
```

---

## 💻 实现设计

### 核心类

```java
/**
 * 画像引导Agent - 多轮对话收集用户偏好
 */
public class ProfileGuidanceAgent {
    
    private final ProfileStore profileStore;
    private final LlmClient llmClient;
    
    /**
     * 开始画像引导流程
     */
    public ConversationSession startGuidance(String userId) {
        return ConversationSession.start(userId, Step.RISK_TOLERANCE);
    }
    
    /**
     * 处理用户回答
     */
    public GuidanceResponse handleAnswer(ConversationSession session, String userInput) {
        Step currentStep = session.getCurrentStep();
        
        // 解析用户输入
        ParsedAnswer answer = parseAnswer(currentStep, userInput);
        
        // 更新会话状态
        session.recordAnswer(currentStep, answer);
        
        // 判断是否需要澄清
        if (answer.needsClarification()) {
            return GuidanceResponse.clarify(
                generateClarification(currentStep, userInput)
            );
        }
        
        // 进入下一步
        Step nextStep = determineNextStep(session);
        
        if (nextStep == null) {
            // 流程完成，生成画像
            InvestorProfile profile = buildProfile(session);
            profileStore.save(profile);
            return GuidanceResponse.complete(profile);
        }
        
        // 返回下一个问题
        return GuidanceResponse.nextQuestion(
            nextStep,
            generateQuestion(nextStep, session)
        );
    }
    
    /**
     * 解析用户输入
     */
    private ParsedAnswer parseAnswer(Step step, String userInput) {
        return switch (step) {
            case RISK_TOLERANCE -> parseRiskTolerance(userInput);
            case INVESTMENT_HORIZON -> parseHorizon(userInput);
            case INVESTMENT_STYLE -> parseStyle(userInput);
            case CAPITAL_SIZE -> parseCapital(userInput);
        };
    }
    
    /**
     * 从会话构建画像
     */
    private InvestorProfile buildProfile(ConversationSession session) {
        return new InvestorProfile(
            session.getUserId(),
            session.getAnswer(Step.RISK_TOLERANCE),
            session.getAnswer(Step.INVESTMENT_HORIZON),
            recommendStyle(session), // 智能推荐风格
            session.getAnswer(Step.CAPITAL_SIZE),
            calculateMaxPosition(session),
            LocalDateTime.now(),
            LocalDateTime.now()
        );
    }
    
    /**
     * 智能推荐投资风格
     */
    private InvestmentStyle recommendStyle(ConversationSession session) {
        RiskTolerance risk = session.getAnswer(Step.RISK_TOLERANCE);
        InvestmentHorizon horizon = session.getAnswer(Step.INVESTMENT_HORIZON);
        
        // 推荐矩阵
        return switch (risk) {
            case CONSERVATIVE -> horizon == InvestmentHorizon.LONG_TERM 
                ? InvestmentStyle.VALUE 
                : InvestmentStyle.BALANCED;
            case AGGRESSIVE -> horizon == InvestmentHorizon.SHORT_TERM 
                ? InvestmentStyle.GROWTH 
                : InvestmentStyle.BALANCED;
            case BALANCED -> InvestmentStyle.BALANCED;
        };
    }
}

/**
 * 会话状态
 */
public class ConversationSession {
    private final String userId;
    private final String sessionId;
    private Step currentStep;
    private final Map<Step, Object> answers;
    private final LocalDateTime startedAt;
    
    public enum Step {
        RISK_TOLERANCE,      // 风险承受能力
        INVESTMENT_HORIZON,  // 投资期限
        INVESTMENT_STYLE,    // 投资风格（可选，可自动推荐）
        CAPITAL_SIZE,        // 资金规模
        CONFIRMATION         // 确认
    }
}

/**
 * 引导响应
 */
public sealed interface GuidanceResponse {
    record NextQuestion(Step step, String question, List<String> options) implements GuidanceResponse {}
    record Clarification(String message) implements GuidanceResponse {}
    record Complete(InvestorProfile profile) implements GuidanceResponse {}
}
```

### 持久化

```java
/**
 * 画像存储
 */
public class ProfileStore {
    
    private final Path baseDir;
    
    public ProfileStore(@Inject("appDir") Path baseDir) {
        this.baseDir = baseDir.resolve("profiles");
    }
    
    public void save(InvestorProfile profile) {
        Path file = baseDir.resolve(profile.userId() + ".json");
        Files.writeString(file, JsonUtils.stringify(profile));
    }
    
    public Optional<InvestorProfile> load(String userId) {
        Path file = baseDir.resolve(userId + ".json");
        if (!Files.exists(file)) return Optional.empty();
        String json = Files.readString(file);
        return Optional.of(JsonUtils.parse(json, InvestorProfile.class));
    }
}
```

---

## 🎨 前端集成（任务23）

### ChatView增强

```vue
<template>
  <div class="profile-guidance">
    <!-- 进度条 -->
    <div class="progress-bar">
      <div class="step" :class="{active: currentStep >= 1, done: currentStep > 1}">
        风险评估
      </div>
      <div class="step" :class="{active: currentStep >= 2, done: currentStep > 2}">
        投资期限
      </div>
      <div class="step" :class="{active: currentStep >= 3, done: currentStep > 3}">
        风格匹配
      </div>
      <div class="step" :class="{active: currentStep >= 4, done: currentStep > 4}">
        资金规模
      </div>
    </div>
    
    <!-- 问题展示 -->
    <div class="question">
      {{ currentQuestion }}
    </div>
    
    <!-- 选项按钮 -->
    <div class="options" v-if="currentOptions">
      <button v-for="option in currentOptions" 
              @click="selectOption(option)">
        {{ option }}
      </button>
    </div>
    
    <!-- 文本输入（资金规模） -->
    <div class="input" v-if="currentStep === 4">
      <input type="number" v-model="capitalInput" placeholder="请输入总资金（万元）">
      <button @click="submitCapital">确认</button>
    </div>
    
    <!-- 画像预览 -->
    <div class="profile-preview" v-if="isComplete">
      <h3>您的投资者画像</h3>
      <div class="profile-item">
        <span class="label">风险承受能力：</span>
        <span class="value">{{ profile.riskTolerance }}</span>
      </div>
      <div class="profile-item">
        <span class="label">投资期限：</span>
        <span class="value">{{ profile.horizon }}</span>
      </div>
      <div class="profile-item">
        <span class="label">推荐风格：</span>
        <span class="value">{{ profile.style }}</span>
      </div>
      <div class="profile-item">
        <span class="label">总资金：</span>
        <span class="value">{{ profile.totalCapital }}万</span>
      </div>
      <button @click="confirmProfile">确认并保存</button>
    </div>
  </div>
</template>

<script setup>
import { ref, computed } from 'vue'

const currentStep = ref(1)
const currentQuestion = ref('')
const currentOptions = ref([])
const answers = ref({})
const profile = ref(null)
const isComplete = ref(false)

async function startGuidance() {
  const resp = await fetch('/api/profile/guidance/start', { method: 'POST' })
  const data = await resp.json()
  currentQuestion.value = data.question
  currentOptions.value = data.options
}

async function selectOption(option) {
  answers.value[currentStep.value] = option
  
  const resp = await fetch('/api/profile/guidance/answer', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ step: currentStep.value, answer: option })
  })
  
  const data = await resp.json()
  
  if (data.type === 'NEXT_QUESTION') {
    currentStep.value++
    currentQuestion.value = data.question
    currentOptions.value = data.options
  } else if (data.type === 'COMPLETE') {
    profile.value = data.profile
    isComplete.value = true
  }
}
</script>
```

---

## 📊 实施计划

### Day 1 (上午4小时)
1. ✅ 设计数据模型（InvestorProfile）
2. ✅ 实现ProfileGuidanceAgent核心逻辑
3. ✅ 实现ConversationSession会话管理
4. ✅ 实现ProfileStore持久化

### Day 1 (下午4小时)
5. ⏳ 实现问题生成逻辑
6. ⏳ 实现答案解析逻辑
7. ⏳ 实现风格推荐矩阵
8. ⏳ 单元测试（10个场景）

### Day 2 (上午4小时)
9. ⏳ API端点实现（/api/profile/guidance/*）
10. ⏳ 与IntentClassifier集成
11. ⏳ 集成测试

---

## ✅ 验收标准

- [ ] 用户可以完成完整的画像引导流程
- [ ] 画像数据正确保存到 `~/.freeway-agent/profiles/default.json`
- [ ] 风格推荐逻辑准确（测试覆盖9种组合）
- [ ] 支持中断恢复（会话持久化）
- [ ] 单元测试覆盖率>80%
- [ ] 前端UI流畅（待任务23完成）

---

**准备好开始编码了吗？我可以立即开始实现ProfileGuidanceAgent！** 🚀
