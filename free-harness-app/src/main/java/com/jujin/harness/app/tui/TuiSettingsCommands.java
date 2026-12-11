package com.jujin.harness.app.tui;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jline.reader.LineReader;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

import com.jujin.harness.app.chat.ChatAgent;

/** 命令组：SETTINGS（B5d 分区路由）。 */
final class TuiSettingsCommands implements TuiCommandGroup {

    private final TuiApiClient api;
    private final TuiSessionState state;
    private final TuiChatView chatView;
    private final TuiApprovalView approvals;

    TuiSettingsCommands(TuiApiClient api, TuiSessionState state, TuiChatView chatView,
            TuiApprovalView approvals) {
        this.api = api;
        this.state = state;
        this.chatView = chatView;
        this.approvals = approvals;
    }

    /** /web 的 else 分支与 /setup 的就绪展示复用系统组。 */
    private TuiSystemCommands system;

    void setSystem(TuiSystemCommands system) {
        this.system = system;
    }

    /** /setup 掩码输入用；main 建好 reader 后注入。 */
    private LineReader reader;

    void setReader(LineReader reader) {
        this.reader = reader;
    }

    @Override public Set<String> commands() {
        return Set.of("/key", "/setup", "/theme", "/web");
    }

    @Override public void handle(String[] parts, Terminal terminal) throws Exception {
        switch (parts[0]) {
            case "/theme" -> {
                if (parts.length < 2) {
                    TuiTerminal.header(terminal, "主题");
                    for (var th : TuiTheme.themes()) {
                        TuiTerminal.println(terminal, "  " + th.id + "	" + th.label
                            + (th.id.equals(TuiTheme.themeId()) ? "  * 当前" : ""));
                    }
                    TuiTerminal.dim(terminal, "  切换：/theme "
                        + String.join(" | ", TuiTheme.themes().stream().map(t -> t.id).toList()));
                    break;
                }
                applyTheme(parts[1], terminal);
            }
            case "/setup" -> setup(terminal);
            case "/key" -> keyCommand(parts.length > 1 ? parts[1] : "", terminal);
            case "/web" -> webCommand(parts.length > 1 ? parts[1] : "", terminal);
            default -> { }
        }
    }

    private void applyTheme(String id, Terminal terminal) throws Exception {
        if (!TuiTheme.setTheme(id)) {
            TuiTerminal.err(terminal, "未知主题: " + id + "；可用: "
                + String.join(", ", TuiTheme.themes().stream().map(t -> t.id).toList()));
            return;
        }
        TuiMain.refreshThemeConstants();
        try {
            api.postJson("/api/settings/tui", Map.of("theme", TuiTheme.themeId()));
        } catch (Exception ignored) {
            TuiTerminal.dim(terminal, "  （当前会话已切换，主题偏好保存失败）");
        }
        TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 主题: " + TuiTheme.themeLabel()
            + " (" + TuiTheme.themeId() + ")" + TuiMain.R);
    }
    private void keyCommand(String which, Terminal terminal) throws Exception {
        String target = which == null ? "" : which.strip().toLowerCase();
        if (target.isEmpty()) { TuiTerminal.hint(terminal, "/key llm | /key search"); return; }
        if (!"llm".equals(target) && !"search".equals(target)) {
            TuiTerminal.hint(terminal, "未知目标 " + target + " — 可选 llm / search");
            return;
        }
        String prompt = "  " + (target.equals("llm") ? "LLM" : "搜索") + " API Key（输入不回显，回车跳过）: ";
        String key;
        try {
            key = readSecret(terminal, prompt);
        } catch (Exception e) {
            return;
        }
        if (key == null || key.isBlank()) { TuiTerminal.dim(terminal, "  已跳过"); return; }
        try {
            if ("llm".equals(target)) {
                api.postJson("/api/setup/llm", Map.of("apiKey", key.strip()));
            } else {
                api.postJson("/api/setup/search", Map.of("apiKey", key.strip()));
            }
            TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 已保存并热生效" + TuiMain.R);
        } catch (Exception e) {
            TuiTerminal.err(terminal, "保存失败：" + e.getMessage());
        }
    }
    private void webCommand(String arg, Terminal terminal) throws Exception {
        String a = arg == null ? "" : arg.strip().toLowerCase();
        if (a.equals("test")) {
            // /web test [query] — 结构化联网自检（不依赖模型选工具）
            String q = arg.strip().length() > 4 ? arg.strip().substring(4).strip() : "";
            webProbe(terminal, q);
            return;
        }
        if (!a.equals("on") && !a.equals("off")) { TuiTerminal.hint(terminal, "/web on | /web off | /web test [query]"); return; }
        try {
            api.postJson("/api/setup/search",
                Map.of("enabled", a.equals("on")));
            TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 联网已" + (a.equals("on") ? "开启" : "关闭") + TuiMain.R);
            system.statusCommand(terminal);
        } catch (Exception e) {
            TuiTerminal.err(terminal, "切换失败：" + e.getMessage());
        }
    }
    private void webProbe(Terminal terminal, String query) {
        String q = query == null || query.isBlank() ? "ping" : query.strip();
        try {
            var d = TuiJson.Json.parse(api.getRaw("/api/setup/web-probe?q="
                + java.net.URLEncoder.encode(q, StandardCharsets.UTF_8), 30));
            boolean enabled = Boolean.TRUE.equals(d.get("enabled"));
            boolean ok = Boolean.TRUE.equals(d.get("ok"));
            TuiTerminal.println(terminal, (ok ? TuiMain.GREEN + "  ✓ " : TuiMain.YELLOW + "  ! ")
                + "联网=" + (enabled ? "开" : "关")
                + " · 后端=" + (d.get("backend") != null ? d.get("backend") : "—")
                + " · " + d.get("detail") + TuiMain.R);
            if (d.get("results") instanceof List<?> rs) {
                for (Object o : rs.stream().limit(5).toList()) {
                    if (o instanceof Map<?, ?> r) {
                        TuiTerminal.dim(terminal, "    - " + r.get("title") + "　" + r.get("url"));
                    }
                }
            }
        } catch (Exception e) {
            TuiTerminal.err(terminal, "联网自检失败：" + e.getMessage());
        }
    }
    private void setup(Terminal terminal) throws Exception {
        var status = TuiJson.Json.parse(api.getRaw("/api/boot/status"));
        // ① LLM 向导：供应商 → Base URL → Key → 模型（/models 探测）→ 保存 → 真实 chat 校验
        if (reader != null) setupLlm(terminal);
        status = TuiJson.Json.parse(api.getRaw("/api/boot/status"));
        // ② 联网（可选）：开关 + 搜索 Key（回车跳过）
        if (reader != null) {
            try {
                String on = reader.readLine("  启用联网搜索？(y/N): ");
                if (on != null && on.strip().toLowerCase().startsWith("y")) {
                    api.postJson("/api/setup/search", Map.of("enabled", true));
                    TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 联网已开启" + TuiMain.R);
                }
                String sk = readSecret(terminal,
                    "  搜索 API Key（可选，回车跳过；配置后走 DeepSeek 搜索）: ");
                if (sk != null && !sk.isBlank()) {
                    api.postJson("/api/setup/search", Map.of("apiKey", sk.strip()));
                    TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 搜索 Key 已保存" + TuiMain.R);
                }
            } catch (Exception ignored) {
                // 联网步骤失败不阻断准备流程
            }
        }
        // ③ 生效状态（脱敏）
        try { system.statusCommand(terminal); } catch (Exception ignored) { }

        if (Boolean.TRUE.equals(status.get("ready"))) {
            terminal.writer().println(new AttributedStringBuilder()
                .append("  ✅ 数据已就绪（无需初始化）", TuiTheme.fg(TuiTheme.Role.SUCCESS)).toAnsi());
            if ("running".equals(backgroundStage(status))) {
                TuiTerminal.dim(terminal, "  后台全市场补数仍在进行（不影响使用）");
            }
            return;
        }
        if ("collecting".equals(TuiJson.str(status, "stage"))) {
            TuiTerminal.dim(terminal, "  初始化已在运行，等待进度…");
        } else {
            TuiTerminal.dim(terminal, "  启动快速初始化：自选 × 近 1 年（已采数据不会重拉）…");
            try {
                api.postJson("/api/boot/start", Map.of());
            } catch (Exception e) {
                TuiTerminal.err(terminal, "启动失败：" + e.getMessage());
                return;
            }
        }
        int consecutiveFailures = 0;
        try {
            for (int i = 0; i < 900; i++) {   // 2s × 900 ≈ 30 分钟
                Thread.sleep(2000);
                Map<String, Object> st;
                try {
                    st = TuiJson.Json.parse(api.getRaw("/api/boot/status"));
                    consecutiveFailures = 0;
                } catch (InterruptedException ie) {
                    throw ie;
                } catch (Exception pollError) {
                    // 单次轮询失败不终止等待：连续 3 次才放弃并提示
                    if (++consecutiveFailures >= 3) {
                        TuiTerminal.clearLine(terminal);
                        TuiTerminal.hint(terminal, "状态轮询连续失败 3 次（" + pollError.getMessage() + "）——稍后再 /setup");
                        return;
                    }
                    continue;
                }
                // 原地刷新一行（\r + 清行），不滚动刷屏
                TuiTerminal.drawLine(terminal, TuiTerminal.statusLine(st, TuiTerminal.barWidth(terminal, 4), "  "));
                if (Boolean.TRUE.equals(st.get("ready"))) {
                    TuiTerminal.clearLine(terminal);
                    terminal.writer().println(new AttributedStringBuilder()
                        .append("  ✅ 初始化完成 — 现在可以 /diag <代码>", TuiTheme.fg(TuiTheme.Role.SUCCESS)).toAnsi());
                    return;
                }
                if ("failed".equals(TuiJson.str(st, "stage"))) {
                    TuiTerminal.clearLine(terminal);
                    terminal.writer().println(TuiMain.RED + "  ✗ " + TuiTerminal.statusLine(st, TuiTerminal.barWidth(terminal, 4), "") + TuiMain.R);
                    TuiTerminal.err(terminal, "初始化未完成：" + TuiJson.str(st, "error"));
                    TuiTerminal.hint(terminal, "可重试 /setup（已采数据不会重拉）");
                    return;
                }
                if ("completed".equals(phaseStatus(st))) {
                    TuiTerminal.clearLine(terminal);
                    TuiTerminal.println(terminal, TuiTerminal.statusLine(st, TuiTerminal.barWidth(terminal, 4), "  "));
                    system.printReadinessIssues(terminal, st);
                    TuiTerminal.hint(terminal, "采集已完成，但仍有股票未就绪 — 按上方原因补数或跳过");
                    return;
                }
            }
        } catch (InterruptedException e) {
            // Ctrl-C 离开准备页 = 跳过（P2-A）：后端在延迟后仍未就绪会自己开始准备
            Thread.currentThread().interrupt();
            deferPreparation();
            throw e;
        }
        TuiTerminal.hint(terminal, "等待超时 — 后台仍在继续，稍后再 /setup 查看");
        deferPreparation();
    }
    private void setupLlm(Terminal terminal) throws Exception {
        Map<String, Object> st;
        try { st = TuiJson.Json.parse(api.getRaw("/api/setup")); }
        catch (Exception e) { st = Map.of(); }
        Map<?, ?> llm = st.get("llm") instanceof Map<?, ?> m ? m : Map.of();
        boolean configured = Boolean.TRUE.equals(llm.get("configured"));
        String currentProvider = TuiJson.strMap(llm, "providerId");
        String currentBase = TuiJson.strMap(llm, "baseUrl");
        if (configured) {
            TuiTerminal.println(terminal, "  LLM    : " + currentProvider + " · "
                + TuiJson.strMap(llm, "masked") + " · " + TuiJson.strMap(llm, "fastModel")
                + " / " + TuiJson.strMap(llm, "deepModel"));
            String again = reader.readLine("  重新配置 LLM？(y/N): ");
            if (again == null || !again.strip().toLowerCase().startsWith("y")) return;
        }

        List<Map<String, Object>> providers = fetchProviders();
        if (providers.isEmpty()) { TuiTerminal.err(terminal, "provider 列表不可用（后端 /api/setup/providers 无响应）"); return; }
        TuiTerminal.println(terminal, "  选择供应商:");
        for (int i = 0; i < providers.size(); i++) {
            var p = providers.get(i);
            TuiTerminal.println(terminal, "   " + (i + 1) + ") " + TuiJson.str(p, "label")
                + (TuiJson.str(p, "id").equals(currentProvider) ? "  ← 当前" : ""));
        }
        String pick = reader.readLine("  序号或 id [1]: ");
        Map<String, Object> provider = providers.get(0);
        if (pick != null && !pick.isBlank()) {
            String v = pick.strip();
            if (v.matches("\\d+")) {
                int idx = Integer.parseInt(v);
                if (idx >= 1 && idx <= providers.size()) provider = providers.get(idx - 1);
            } else {
                for (var p : providers) {
                    if (TuiJson.str(p, "id").equalsIgnoreCase(v)) { provider = p; break; }
                }
            }
        }
        String pid = TuiJson.str(provider, "id");
        String baseDef = TuiJson.str(provider, "baseUrl");
        String base = reader.readLine("  Base URL"
            + (baseDef.isBlank() ? "" : " [" + baseDef + "]") + ": ");
        if (base == null || base.isBlank()) base = baseDef;
        if (base.isBlank()) { TuiTerminal.err(terminal, "Base URL 不能为空"); return; }

        String key;
        try { key = readSecret(terminal, "  API Key（输入不回显，回车保留现值）: "); }
        catch (Exception e) { key = null; }
        boolean keyOptional = Boolean.TRUE.equals(provider.get("keyOptional"));
        boolean providerChanged = !pid.equals(currentProvider) || !base.equals(currentBase);
        if ((key == null || key.isBlank()) && !configured && !keyOptional) {
            TuiTerminal.dim(terminal, "  未输入 key，跳过 LLM 配置（可稍后 /setup 重来）");
            return;
        }
        if ((key == null || key.isBlank()) && configured && providerChanged && !keyOptional) {
            TuiTerminal.err(terminal, "切换供应商/网关需要输入新 API Key（避免把旧 key 发到新网关）");
            return;
        }

        List<String> models = probeModels(terminal, base, key);
        String fastDef = TuiJson.str(provider, "fastModel");
        String fast = chooseModel(terminal, models, fastDef, "fast");
        if (fast.isBlank()) { TuiTerminal.dim(terminal, "  未选择模型，跳过"); return; }
        String deepDef = TuiJson.str(provider, "deepModel");
        if (deepDef.isBlank()) deepDef = fast;
        String deep = chooseModel(terminal, models, deepDef, "deep");

        var body = new LinkedHashMap<String, Object>();
        body.put("providerId", pid);
        body.put("baseUrl", base);
        if (key != null && !key.isBlank()) body.put("apiKey", key.strip());
        else if (!configured && keyOptional) body.put("apiKey", "local-no-key");
        body.put("fastModel", fast);
        body.put("deepModel", deep.isBlank() ? fast : deep);
        try {
            api.postJson("/api/setup/llm", body);
        } catch (Exception e) {
            TuiTerminal.err(terminal, "LLM 配置保存失败：" + e.getMessage());
            return;
        }
        try {
            var check = api.postJson("/api/setup/test", Map.of("target", "llm"));
            if (Boolean.TRUE.equals(check.get("ok"))) {
                TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ LLM 已配置并通过真实 chat 校验（"
                    + check.get("detail") + "）" + TuiMain.R);
            } else {
                TuiTerminal.err(terminal, "LLM 已保存，但连通性校验失败：" + check.get("detail"));
                TuiTerminal.dim(terminal, "  可重新 /setup 覆盖；手工改 config.toml/config.json 约 1s 内自动生效");
            }
        } catch (Exception e) {
            TuiTerminal.dim(terminal, "  LLM 已保存；连通性校验请求失败：" + e.getMessage());
        }
    }
    private String readSecret(Terminal terminal, String prompt) throws Exception {
        var saved = terminal.getAttributes();
        try {
            var noEcho = new org.jline.terminal.Attributes(saved);
            noEcho.setLocalFlag(org.jline.terminal.Attributes.LocalFlag.ECHO, false);
            terminal.setAttributes(noEcho);
            return reader.readLine(prompt, '*');
        } finally {
            terminal.setAttributes(saved);
        }
    }
    private List<Map<String, Object>> fetchProviders() {
        try {
            var m = TuiJson.Json.parse(api.getRaw("/api/setup/providers"));
            if (m.get("providers") instanceof List<?> list) {
                var out = new ArrayList<Map<String, Object>>();
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> raw)) continue;
                    var item = new LinkedHashMap<String, Object>();
                    raw.forEach((k, v) -> item.put(String.valueOf(k), v));
                    out.add(item);
                }
                return out;
            }
        } catch (Exception ignored) {
            // 端点不可用：返回空表，由调用方提示
        }
        return List.of();
    }
    private List<String> probeModels(Terminal terminal, String base, String key) {
        var body = new LinkedHashMap<String, Object>();
        body.put("baseUrl", base);
        if (key != null && !key.isBlank()) body.put("apiKey", key.strip());
        try {
            var r = api.postJson("/api/setup/models", body);
            var out = new ArrayList<String>();
            if (r.get("models") instanceof List<?> list) {
                for (Object o : list) {
                    if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o));
                }
            }
            String err = TuiJson.str(r, "error");
            if (!err.isBlank()) TuiTerminal.dim(terminal, "  模型列表探测失败（可手输）: " + err);
            return out;
        } catch (Exception e) {
            TuiTerminal.dim(terminal, "  模型列表探测失败（可手输）: " + e.getMessage());
            return List.of();
        }
    }
    private String chooseModel(Terminal terminal, List<String> models, String def,
                               String label) throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (models.isEmpty()) {
                String v = reader.readLine("  输入 " + label + " 模型名"
                    + (def.isBlank() ? "" : " [" + def + "]") + ": ");
                if (v == null || v.isBlank()) {
                    if (!def.isBlank()) return def;
                    TuiTerminal.dim(terminal, "  模型名不能为空");
                    continue;
                }
                return v.strip();
            }
            int show = Math.min(models.size(), 20);
            TuiTerminal.println(terminal, "  可选模型（" + label + "）:");
            for (int i = 0; i < show; i++) {
                TuiTerminal.println(terminal, "   " + (i + 1) + ") " + models.get(i));
            }
            String pick = reader.readLine("  选择 " + label + " 模型（序号/模型名"
                + (def.isBlank() ? "" : "，回车用 " + def) + "）: ");
            if (pick == null || pick.isBlank()) {
                if (!def.isBlank()) return def;
                return models.get(0);
            }
            pick = pick.strip();
            if (pick.matches("\\d+")) {
                int idx = Integer.parseInt(pick);
                if (idx >= 1 && idx <= models.size()) return models.get(idx - 1);
                TuiTerminal.dim(terminal, "  序号超出范围");
                continue;
            }
            return pick;
        }
        return "";
    }
    private void deferPreparation() {
        try {
            api.postJson("/api/boot/defer", Map.of());
        } catch (Exception ignored) {
            // 已经要走了，通知失败不拦路
        }
    }

    private static String phaseStatus(Map<String, Object> status) {
        Object p = status != null ? status.get("phases") : null;
        return p instanceof Map<?, ?> m && m.get("status") != null
            ? String.valueOf(m.get("status")) : "";
    }
    private static String backgroundStage(Map<String, Object> status) {
        Object bg = status.get("background");
        return bg instanceof Map<?, ?> m && m.get("stage") != null
            ? String.valueOf(m.get("stage")) : "";
    }
}
