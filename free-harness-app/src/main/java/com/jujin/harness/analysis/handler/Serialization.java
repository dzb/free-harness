package com.jujin.harness.analysis.handler;

import com.jujin.harness.diagnosis.DiagnosisEvent;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared serialization helpers for analysis handlers.
 */
public final class Serialization {

    private Serialization() {}

    public static final class Serialize {
        public static Map<String, Object> eventMap(DiagnosisEvent e) {
            var m = new LinkedHashMap<String, Object>();
            m.put("node", e.node()); m.put("status", e.status());
            m.put("label", e.label()); m.put("message", e.message());
            m.put("progress", e.progress());
            if (e.extra() != null && !e.extra().isEmpty()) m.put("extra", e.extra());
            return m;
        }    /** URL 解码（轮次 7 安全审计注记：freeway 路由层已对路径变量解码并拒绝
     *  穿越段——本方法属<b>冗余二次解码</b>，现有 18 个调用点下游均有白名单兜底
     *  （TickerNormalizer/safeId），暂不移除以避免行为回归；<b>新调用点勿再用</b>，
     *  直接用 pathVar（%252e 二次编码攻击形态靠免二次解码天然消除）。 */

        public static String decode(String s) {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        }
    }
}
