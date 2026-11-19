package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** chat 的工具面：run_diagnosis 必须在（否则「诊断一下茅台」答"没有这个能力"）。 */
class ChatSpecTest {

    @Test
    void chatToolFaceIncludesRunDiagnosis() {
        assertTrue(ChatAgent.SPEC.abilityIds().contains("diagnosis-run"),
            "chat 必须能发起新诊断: " + ChatAgent.SPEC.abilityIds());
        assertTrue(ChatAgent.SPEC.abilityIds().contains("diagnosis-history"),
            "读缓存能力不能被挤掉");
    }
}
