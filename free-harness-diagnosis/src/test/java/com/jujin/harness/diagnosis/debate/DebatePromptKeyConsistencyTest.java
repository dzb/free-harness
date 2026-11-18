package com.jujin.harness.diagnosis.debate;
import com.jujin.harness.diagnosis.analyst.AnalystBase;

import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import java.lang.reflect.Field;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * prompt JSON 模板键 ↔ 代码读取常量 一致性守卫（审计 1.1 根因：契约分散多副本、零校验）。
 *
 * <p>模板多写一个键 = 白付 token 没人读；模板少写一个键 = 代码永远读到 null
 * （rebuttal/price_path 事故原样）。双向断言把这类漂移变成测试失败。
 */
class DebatePromptKeyConsistencyTest {

    private static TreeSet<String> templateKeys() {
        var keys = new TreeSet<String>();
        Matcher m = Pattern.compile("\"(llm_[a-z0-9_]+)\":").matcher(DebateBullBear.debateOutputSpec());
        while (m.find()) keys.add(m.group(1));
        return keys;
    }

    private static TreeSet<String> readKeys() throws Exception {
        var keys = new TreeSet<String>();
        for (Field f : DiagnosisKeys.class.getFields()) {
            if (f.getName().startsWith("LLM_DEBATE_") && f.getType() == String.class) {
                keys.add((String) f.get(null));
            }
        }
        keys.add("llm_falsifier"); // 经字符串字面量读取（与 AnalystBase 同约定）
        return keys;
    }

    @Test
    void templateEmitsExactlyWhatCodeReads() throws Exception {
        var template = templateKeys();
        var reads = readKeys();
        assertFalse(template.isEmpty(), "模板键解析失败");
        assertEquals(reads, template,
            "DebateBullBear prompt 模板键与代码读取键必须完全一致（漂移即失败）");
    }
}
