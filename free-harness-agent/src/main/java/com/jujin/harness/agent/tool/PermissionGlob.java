package com.jujin.harness.agent.tool;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * 权限规则的参数 glob —— 只支持 {@code *}（任意长度）与 {@code ?}（单字符），
 * 其余字符按字面量匹配，**区分大小写**。
 *
 * <p>刻意不开放完整正则：用户规则文件是配置面，不应获得回溯/ReDoS 能力。
 * 例：{@code https://*.evil.example/*}、{@code 600519}、{@code true}。
 */
public final class PermissionGlob {

    private static final Set<Character> REGEX_SPECIAL = Set.of(
        '.', '\\', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '-');

    private PermissionGlob() {
    }

    /** 编译 glob；模式为空抛 {@link IllegalArgumentException}。 */
    public static Pattern compile(String glob) {
        if (glob == null || glob.isBlank()) {
            throw new IllegalArgumentException("glob pattern 不能为空");
        }
        var regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                regex.append(".*");
            } else if (c == '?') {
                regex.append('.');
            } else if (REGEX_SPECIAL.contains(c)) {
                regex.append('\\').append(c);
            } else {
                regex.append(c);
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }

    /** 便捷匹配（每次编译；规则加载期应缓存 {@link #compile(String)}）。 */
    public static boolean matches(String glob, String value) {
        return value != null && compile(glob).matcher(value).matches();
    }
}
