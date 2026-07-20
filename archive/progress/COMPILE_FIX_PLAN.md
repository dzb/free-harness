# 编译错误修复计划

> 状态: 分析中

---

## 🐛 主要问题分类

### 1. 导入缺失 (Import Issues)
- LocalDataStore - 未找到
- Freeway HTTP/IOC 类 - 包名可能不对
- javax.inject.Singleton - 依赖缺失

### 2. API 不匹配 (API Mismatch)
- HttpContext.query() - 方法名可能不对
- HttpContext.setHeader() - 方法名可能不对
- ChatAgent 构造函数参数顺序不对

### 3. 类依赖问题
- AgentToolsImpl 引用了不存在的类
- ChatModule 使用了未定义的注解

---

## 🔍 逐个检查现有类

### Step 1: 检查 LocalDataStore
需要确认是否存在及其包名

### Step 2: 检查 Freeway API
需要查看实际的 HttpContext API

### Step 3: 检查依赖
需要确认 pom.xml 中的依赖是否完整

---

## 🚀 修复策略

由于编译错误较多，我建议：

### 方案A: 简化集成 (推荐)
1. 先注释掉 ChatModule
2. 先注释掉 AgentToolsImpl
3. 只保留核心类编译通过
4. 逐步添加回来

### 方案B: 逐个修复
1. 修复导入问题
2. 修复 API 调用
3. 修复构造函数
4. 验证编译

---

**建议**: 先用方案A快速验证核心功能，再逐步完善。

现在开始修复吗？
