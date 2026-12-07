package com.jujin.harness.app.tui;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.kernel.config.ConfigFile;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TUI 客户端偏好（持久化到当前生效的配置文件：{@code config.toml} 优先 / {@code config.json}）。
 *
 * <p>目前只有一项：{@code TUI_TRACE_EXPANDED} — 工具轨迹是否实时展开（默认 false 折叠）。
 * TUI 是独立进程，偏好存后端配置而不是本机临时文件：换终端/远程连同一后端也能记住。
 */
public final class TuiSettingsService {

    public static final String TRACE_EXPANDED = "TUI_TRACE_EXPANDED";
    public static final String ACTIVE_ACCOUNT = "TUI_ACTIVE_ACCOUNT";
    public static final String THEME = "TUI_THEME";

    /** null = 每次按 DataLayout 解析当前配置目录（生产）；测试可传临时目录。 */
    private final Path configDir;

    @Inject
    public TuiSettingsService() {
        this(null);
    }

    TuiSettingsService(Path configDir) {
        this.configDir = configDir;
    }

    public boolean traceExpanded() {
        try {
            var active = active();
            if (!active.exists()) return false;
            String v = ConfigFile.readFlat(active).get(TRACE_EXPANDED);
            return v != null && Boolean.parseBoolean(v.strip());
        } catch (IOException e) {
            return false;
        }
    }

    public String theme() {
        try {
            var active = active();
            if (!active.exists()) return TuiTheme.themeId();
            String v = ConfigFile.readFlat(active).get(THEME);
            return v != null && TuiTheme.isTheme(v) ? v.strip() : TuiTheme.themeId();
        } catch (IOException e) {
            return TuiTheme.themeId();
        }
    }

    public void setTheme(String themeId) throws IOException {
        if (!TuiTheme.isTheme(themeId)) {
            throw new IllegalArgumentException("未知 TUI 主题: " + themeId);
        }
        putSetting(THEME, themeId.strip());
    }

    public String activeAccount() {
        try {
            var active = active();
            if (!active.exists()) return "default";
            String v = ConfigFile.readFlat(active).get(ACTIVE_ACCOUNT);
            return v == null || v.isBlank() ? "default" : v.strip();
        } catch (IOException e) {
            return "default";
        }
    }

    public void setActiveAccount(String accountId) throws IOException {
        putSetting(ACTIVE_ACCOUNT, accountId);
    }

    private void putSetting(String key, Object value) throws IOException {
        var active = active();
        Map<String, Object> root;
        try {
            root = new LinkedHashMap<>(ConfigFile.readTree(active));
        } catch (IOException e) {
            root = new LinkedHashMap<>();
        }
        root.put(key, value);
        ConfigFile.write(active, root);
    }

    public void setTraceExpanded(boolean expanded) throws IOException {
        var active = active();
        Map<String, Object> root;
        try {
            root = new LinkedHashMap<>(ConfigFile.readTree(active));
        } catch (IOException e) {
            root = new LinkedHashMap<>();
        }
        root.put(TRACE_EXPANDED, expanded);
        ConfigFile.write(active, root);
    }

    private ConfigFile.Active active() {
        return ConfigFile.resolve(configDir != null ? configDir : DataLayout.configDir());
    }
}
