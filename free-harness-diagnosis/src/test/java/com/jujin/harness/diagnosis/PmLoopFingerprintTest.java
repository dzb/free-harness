package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PM loop 静态 prompt 指纹的覆盖面钉子（审计 2026-11-18-R2 A9 复核）。
 *
 * <p>背景：指纹最初只哈希 SPEC + JSON 模板——改 preamble（取证纪律/取价规则）、
 * outputSpec 完整性自检、或任何工具描述后，同日缓存仍命中旧 prompt 产出的结果。
 * 本测试断言各 prompt 面的<b>代表片段</b>必须出现在指纹串里：哪天有人把这些
 * 面从指纹中摘掉（或重写文案后指纹没跟上），这里直接红。
 */
class PmLoopFingerprintTest {

    @Test
    void fingerprintCoversAllPromptSurfaces() {
        String fp = PmLoopDiagnosis.promptFingerprint();
        assertNotNull(fp);
        assertFalse(fp.isBlank());

        // SPEC
        assertTrue(fp.contains("pm-loop"), "SPEC id 须覆盖");
        // preamble 静态段：身份句 + 取证纪律/取价规则
        assertTrue(fp.contains("投资决策负责人"), "身份句须覆盖");
        assertTrue(fp.contains("你可以在本轮自主决定做什么"), "自主性段须覆盖");
        assertTrue(fp.contains("get_quote 与 get_valuation_history 取证"), "取价规则须覆盖");
        assertTrue(fp.contains("不要用新闻搜索找价格"), "反新闻取价须覆盖");
        // 数据免疫段
        assertTrue(fp.contains("外部数据边界"), "dataImmunity 段须覆盖（若文案演进同步这里）");
        // outputSpec：JSON 模板 + 完整性自检
        assertTrue(fp.contains("输出格式"), "outputSpec 头须覆盖");
        assertTrue(fp.contains("完整性自检"), "完整性自检段须覆盖（A9 残余项）");
        assertTrue(fp.contains("invalidation"), "invalidation 契约须覆盖");
        assertTrue(fp.contains("assumptions"), "assumptions 契约须覆盖");
    }

    @Test
    void fingerprintCoversToolSchemas() {
        String fp = PmLoopDiagnosis.promptFingerprint();
        // 工具面 schema（LLM 可见的 name/description）——改工具描述必须失效缓存
        assertTrue(fp.contains("ask_analyst"), "orchestration 工具须覆盖");
        assertTrue(fp.contains("get_quote"), "quotes 工具须覆盖");
        assertTrue(fp.contains("memory_search"), "memory 工具须覆盖");
        // schema 里的参数描述也是模型上下文的一部分
        assertTrue(fp.contains("分析师维度"), "ask_analyst 参数描述须覆盖");
    }

    @Test
    void fingerprintIsStableAcrossCalls() {
        // 纯静态拼接——两次调用必须字节一致（缓存键稳定性的底线）
        assertEquals(PmLoopDiagnosis.promptFingerprint(), PmLoopDiagnosis.promptFingerprint());
    }
}
