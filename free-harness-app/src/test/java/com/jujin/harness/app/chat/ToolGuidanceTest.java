package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工具选择引导：chat 系统提示必须点名四个专用工具，避免模型自己拼一堆原子工具
 * （真机实测：茅台 vs 美的 被拆成 8 次 get_quote/get_valuation_history/get_indicator）。
 */
class ToolGuidanceTest {

    private static String prompt() throws Exception {
        Method m = ChatAgent.class.getDeclaredMethod("chatPrompt");
        m.setAccessible(true);
        return (String) m.invoke(null);
    }

    @Test
    void promptHasToolSelectionSection() throws Exception {
        String p = prompt();
        assertTrue(p.contains("## 工具选择（优先用专用工具）"), "提示段必须存在");
    }

    @Test
    void promptNamesTheDedicatedTools() throws Exception {
        String p = prompt();
        assertTrue(p.contains("compare_diagnoses"), "多股对比必须点名 compare_diagnoses");
        assertTrue(p.contains("get_pulse"), "个股快照必须点名 get_pulse");
        assertTrue(p.contains("screen_stocks"), "全市场筛选必须点名 screen_stocks");
        assertTrue(p.contains("data_status"), "数据状态必须点名 data_status");
    }

    @Test
    void promptNamesBatchAndTrendTools() throws Exception {
        String p = prompt();
        assertTrue(p.contains("batch_analyze"), "批量分析必须点名 batch_analyze");
        assertTrue(p.contains("get_batch_status"), "批量进度必须点名 get_batch_status");
        assertTrue(p.contains("get_diagnosis_trend"), "历史走势必须点名 get_diagnosis_trend");
    }

    @Test
    void promptRoutesProfileSetupToUpdateProfile() throws Exception {
        String p = prompt();
        assertTrue(p.contains("update_profile"), "画像设置必须点名 update_profile");
        assertTrue(p.contains("不要用 memory_write 代替画像"),
            "必须明确禁止把画像只写进长期记忆（2026-12-09 真机回归）");
    }

    @Test
    void promptRequiresExplainingSourceAndDegradation() throws Exception {
        String p = prompt();
        assertTrue(p.contains("## 数据口径"), "必须常驻数据口径段");
        assertTrue(p.contains("必须说明"), "必须要求回答里说明来源/日期/降级");
        assertTrue(p.contains("source"), p);
        assertTrue(p.contains("asOf"), p);
        assertTrue(p.contains("degraded"), p);
        assertTrue(p.indexOf("## 数据口径") > p.indexOf("## 工具选择"),
            "数据口径段应追加在末尾（前缀稳定）");
    }

    @Test
    void promptForbidsHandRollingAtomicTools() throws Exception {
        String p = prompt();
        assertTrue(p.contains("不要自己拼 get_quote"), "必须明确劝阻逐只拼原子工具");
        assertTrue(p.contains("data_status"), "数据覆盖/健康必须点名 data_status");
    }
}
