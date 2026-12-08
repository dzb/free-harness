package com.jujin.harness.agent.approval;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 一次 agent 运行的审批上下文 —— 会话级模式 + 「总是允许」记忆。
 *
 * <p>吸收自 solon-ai {@code RememberedApprovals} 的关键安全边界：
 * <ul>
 *   <li><b>只对本会话生效</b>：不进全局 PermissionEngine（一个人的放行不能放大到所有会话）</li>
 *   <li><b>逐字匹配</b>：记忆的是「工具名 + 完整参数」指纹，不是工具级放行；
 *       批准 {@code watchlist_add 600519} 不会顺带批准 {@code watchlist_add 000001}</li>
 *   <li><b>有上限</b>：最多 {@value #MAX_REMEMBERED} 条，超出淘汰最早的一条</li>
 * </ul>
 *
 * <p>模式与记忆都可变；由宿主会话持有（ChatAgent 按 sessionId 一份），
 * 不跨进程持久化——重启后重新询问，宁可多问一次，不跨会话放行。
 */
public final class ApprovalScope {

    public static final int MAX_REMEMBERED = 100;

    private volatile ApprovalMode mode;
    /** 插入序 = 记忆先后；synchronized 保护。 */
    private final LinkedHashSet<String> remembered = new LinkedHashSet<>();
    private final int maxRemembered;

    public ApprovalScope(ApprovalMode mode) {
        this(mode, MAX_REMEMBERED);
    }

    public ApprovalScope(ApprovalMode mode, int maxRemembered) {
        this.mode = mode != null ? mode : ApprovalMode.ASK;
        this.maxRemembered = Math.max(1, maxRemembered);
    }

    /** 缺省审批上下文：每次询问、无记忆。 */
    public static ApprovalScope ask() {
        return new ApprovalScope(ApprovalMode.ASK);
    }

    public ApprovalMode mode() {
        return mode;
    }

    public void setMode(ApprovalMode mode) {
        this.mode = mode != null ? mode : ApprovalMode.ASK;
    }

    /**
     * 记住一次批准（工具 + 完整参数指纹）。返回 true = 新记住，false = 已存在。
     * 重复记住会移到末尾（最近使用优先保留）。
     */
    public synchronized boolean remember(String toolName, Map<String, Object> args) {
        if (toolName == null || toolName.isBlank()) return false;
        String key = fingerprint(toolName, args);
        if (remembered.remove(key)) {
            remembered.add(key);
            return false;
        }
        while (remembered.size() >= maxRemembered) {
            var it = remembered.iterator();
            it.next();
            it.remove();
        }
        remembered.add(key);
        return true;
    }

    /** 本次会话是否已记住「这个工具 + 这组参数」。 */
    public synchronized boolean isRemembered(String toolName, Map<String, Object> args) {
        return toolName != null && remembered.contains(fingerprint(toolName, args));
    }

    public synchronized int rememberedCount() {
        return remembered.size();
    }

    /** 诊断/观测用：只返回条数所需的信息，不暴露参数内容。 */
    public synchronized List<String> rememberedKeys() {
        return List.copyOf(remembered);
    }

    public synchronized void clearRemembered() {
        remembered.clear();
    }

    /**
     * 参数指纹：工具名 + 规范化 JSON（对象键排序、数组保序）的 SHA-256。
     *
     * <p>用哈希而不是原串：记忆集合有上限，但参数可能较大（例如 memory_write 正文）；
     * 哈希把内存占用固定为 64 字符。规范化保证同一组参数的不同 Map 顺序命中同一条。
     */
    public static String fingerprint(String toolName, Map<String, Object> args) {
        String canonical = canonicalJson(args == null ? Map.of() : args);
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((toolName + "\u0000" + canonical)
                .getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            // JDK 必然支持 SHA-256；走到这里只可能是环境被裁剪，退回原文（仍正确，只是占内存）
            return toolName + "\u0000" + canonical;
        }
    }

    /** 稳定 JSON：对象键字典序、数组保序、字符串转义、null。 */
    static String canonicalJson(Object value) {
        var sb = new StringBuilder();
        appendCanonical(sb, value);
        return sb.toString();
    }

    private static void appendCanonical(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            appendString(sb, s);
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append(value);
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            var keys = new ArrayList<String>();
            for (Object k : map.keySet()) keys.add(String.valueOf(k));
            keys.sort(String::compareTo);
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                appendString(sb, k);
                sb.append(':');
                appendCanonical(sb, map.get(k));
            }
            sb.append('}');
        } else if (value instanceof com.jujin.freeway.commons.json.JsonObject jo) {
            sb.append('{');
            var keys = new ArrayList<>(jo.keySet());
            keys.sort(String::compareTo);
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                appendString(sb, k);
                sb.append(':');
                appendCanonical(sb, jo.get(k));
            }
            sb.append('}');
        } else if (value instanceof com.jujin.freeway.commons.json.JsonArray ja) {
            sb.append('[');
            for (int i = 0; i < ja.size(); i++) {
                if (i > 0) sb.append(',');
                appendCanonical(sb, ja.get(i));
            }
            sb.append(']');
        } else if (value instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object item : it) {
                if (!first) sb.append(',');
                first = false;
                appendCanonical(sb, item);
            }
            sb.append(']');
        } else if (value.getClass().isArray()) {
            sb.append('[');
            int n = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                appendCanonical(sb, java.lang.reflect.Array.get(value, i));
            }
            sb.append(']');
        } else {
            // JsonObject / 其他结构化值：用其 JSON 表示再规范化一次
            String json = com.jujin.freeway.commons.json.JsonUtils.toJson(value);
            if (json != null && !json.isBlank()) {
                try {
                    var parsed = com.jujin.freeway.commons.json.JsonUtils.parse(json);
                    if (parsed != null) {
                        appendCanonical(sb, parsed);
                        return;
                    }
                } catch (Exception ignored) {
                    // 不是合法 JSON —— 按字符串处理
                }
            }
            appendString(sb, String.valueOf(value));
        }
    }

    private static void appendString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}
