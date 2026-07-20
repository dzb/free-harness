package com.jujin.agent.analysis.handler;

import com.jujin.agent.analyst.DiagnosisEvent;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared serialization helpers for analysis handlers.
 */
public final class AnalysisSerialization {

    private AnalysisSerialization() {}

    public static final class Serialize {
        public static Map<String, Object> eventMap(DiagnosisEvent e) {
            var m = new LinkedHashMap<String, Object>();
            m.put("node", e.node()); m.put("status", e.status());
            m.put("label", e.label()); m.put("message", e.message());
            m.put("progress", e.progress());
            if (e.extra() != null && !e.extra().isEmpty()) m.put("extra", e.extra());
            return m;
        }
        public static String decode(String s) {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        }
    }
}
