package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 深度诊断附件暂存 — 单次消费、缺失/空值安全、TTL 语义。 */
class DiagnosisAttachmentStashTest {

    @Test
    void takeIsSingleConsumption() {
        DiagnosisAttachmentStash.put("k1", "报表内容 ZEBRA-1");
        assertEquals("报表内容 ZEBRA-1", DiagnosisAttachmentStash.take("k1"));
        assertNull(DiagnosisAttachmentStash.take("k1"), "单次消费——二次取回为 null");
    }

    @Test
    void missingAndBlankKeysAreSafe() {
        assertNull(DiagnosisAttachmentStash.take(null));
        assertNull(DiagnosisAttachmentStash.take("  "));
        assertNull(DiagnosisAttachmentStash.take("never-put"));
    }

    @Test
    void blankTextNotStored() {
        DiagnosisAttachmentStash.put("k2", "   ");
        assertNull(DiagnosisAttachmentStash.take("k2"), "空白附件不占位");
        DiagnosisAttachmentStash.put(null, "x");
        DiagnosisAttachmentStash.put("k3", null);
        assertNull(DiagnosisAttachmentStash.take("k3"));
    }
}
