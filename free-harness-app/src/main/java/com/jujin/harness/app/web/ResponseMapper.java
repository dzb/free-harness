package com.jujin.harness.app.web;

import com.jujin.harness.diagnosis.DiagnosisEvent;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared response-mapping helpers for analysis handlers（原 Serialization.Serialize
 * 扁平化——名词包动词的嵌套消除，审计 2026-11-18 N10）。
 *
 * <p>URL 解码不在这里（审计 2026-11-19 F5 删除）：freeway 路由层已对 path variable
 * 解码一次并拒绝穿越段——应用侧二次解码会把 {@code %252e%252e} 还原成 {@code ..}。
 * 调用点直接用 {@code pathVar}（形状回归见 ResponseMapperDecodeTest）。
 */
public final class ResponseMapper {

    private ResponseMapper() {}

    public static Map<String, Object> eventMap(DiagnosisEvent e) {
        var m = new LinkedHashMap<String, Object>();
        m.put("node", e.node()); m.put("status", e.status());
        m.put("label", e.label()); m.put("message", e.message());
        m.put("progress", e.progress());
        if (e.extra() != null && !e.extra().isEmpty()) m.put("extra", e.extra());
        return m;
    }
}
