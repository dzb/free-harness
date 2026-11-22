package com.jujin.harness.infra.web;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.harness.kernel.ApiKeySanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 搜索/抓取凭据与联网开关的单一持有者（仿 {@code LlmCredentials}）。
 *
 * <p>启动时从配置快照初始化；{@code POST /api/setup/search} 运行时热更新
 * key / base / 后端链 / 联网开关——{@link WebToolsService} 每次调用读这里，
 * 凭据变了就重建后端链，无需重启。
 *
 * <p><b>为什么不回退 LLM key</b>：搜索端点（{@code /v1/tools/search}）与 LLM 网关不是
 * 同一个服务，拿 LLM 的 key 去打必然 401。没配就是没配：deepseek 后端跳过，只剩 DDG 兜底。
 */
public final class SearchCredentials {

    private static final Logger LOG = LoggerFactory.getLogger(SearchCredentials.class);

    public static final String DEFAULT_BASE = "https://api.deepseek.com";
    public static final String DEFAULT_BACKENDS = "deepseek,ddg";

    private volatile String apiKey;
    private volatile String baseUrl;
    private volatile String backends;
    /** 三态：null = 从没显式设过（跟随是否有搜索 key）；true/false = 用户/配置显式定过。 */
    private volatile Boolean explicitEnabled;
    /** 变更计数：WebToolsService 据此判断要不要重建后端链。 */
    private volatile long version;

    @Inject
    public SearchCredentials(
        @Symbol("${SEARCH_API_KEY:}") String apiKey,
        @Symbol("${SEARCH_API_BASE:" + DEFAULT_BASE + "}") String baseUrl,
        @Symbol("${WEB_SEARCH_BACKENDS:" + DEFAULT_BACKENDS + "}") String backends,
        // 空默认值 = 从未设置过（三态）；显式 true/false 才锁定开关
        @Symbol("${WEB_TOOLS_ENABLED:}") String enabled
    ) {
        this.apiKey = normalize(apiKey);
        // 老用户升级上来 config.json 里可能已经是脏值（终端括起粘贴残留）→ 内存清洗 + 告警，
        // 不回写文件（避免悄悄改用户配置）。告警只报长度，绝不打印 key 内容。
        if (ApiKeySanitizer.changed(apiKey, this.apiKey)) {
            LOG.warn(ApiKeySanitizer.warning("SEARCH_API_KEY", apiKey, this.apiKey));
        }
        this.baseUrl = normalizeBase(baseUrl);
        this.backends = normalizeBackends(backends);
        this.explicitEnabled = parseTriState(enabled);
    }

    // 测试直接 new 上面的 @Inject 构造器即可（@Symbol 注解只在容器里解释，直呼就是普通参数）。

    public String apiKey() { return apiKey; }
    public String baseUrl() { return baseUrl; }
    public String backends() { return backends; }
    /**
     * 联网是否启用（**唯一判定入口**：web-probe、web_search/web_fetch、/api/setup 全走这里）。
     *
     * <p>三态：显式 true/false 优先；从没设过 → 跟随有没有搜索 Key
     * （有 key 视为想用联网，无 key 默认关）。
     */
    public boolean enabled() {
        Boolean explicit = explicitEnabled;
        return explicit != null ? explicit : configured();
    }

    /** 开关来源：{@code explicit}（显式配置/显式切换）或 {@code auto-key}（跟随 key）。 */
    public String enabledSource() {
        return explicitEnabled != null ? "explicit" : "auto-key";
    }

    /** 解析三态配置：空/空白 → null（未设置）；"true"/"false" → 对应值；非法 → null。 */
    public static Boolean parseTriState(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.strip().toLowerCase();
        if (v.equals("true")) return Boolean.TRUE;
        if (v.equals("false")) return Boolean.FALSE;
        return null;
    }
    public long version() { return version; }

    /** 搜索后端是否有可用凭据（没配 key → deepseek 链直接跳过）。 */
    public boolean configured() {
        return apiKey != null && !apiKey.isBlank();
    }

    /** 显式切换（agent 的 set_web_tools / TUI /web on|off）——锁定开关，不再跟随 key。 */
    public synchronized void setEnabled(boolean value) {
        if (!Boolean.valueOf(value).equals(this.explicitEnabled)) {
            this.explicitEnabled = value;
            this.version++;
        }
    }

    /**
     * 热更新。{@code clear=true} 清空 key；空串 key 等同清空。
     * {@code baseUrl}/{@code backends} 为 null 时保留现值。
     */
    public synchronized void update(String apiKey, String baseUrl, String backends, Boolean enabled,
                                    boolean clear) {
        if (clear) {
            this.apiKey = "";
        } else if (apiKey != null) {
            this.apiKey = normalize(apiKey);
        }
        if (baseUrl != null && !baseUrl.isBlank()) this.baseUrl = normalizeBase(baseUrl);
        if (backends != null && !backends.isBlank()) this.backends = normalizeBackends(backends);
        // 显式 enabled 优先；否则按「刚配了 key = 想用联网 / 清空 key = 关掉」收敛
        if (enabled != null) {
            this.explicitEnabled = enabled;
        } else if (clear) {
            this.explicitEnabled = Boolean.FALSE;
        } else if (apiKey != null && !apiKey.isBlank()) {
            this.explicitEnabled = Boolean.TRUE;
        }
        this.version++;
    }

    /** 脱敏展示：只保留末 4 位；未配置返回 null。 */
    public String masked() {
        String key = apiKey;
        if (key == null || key.isBlank()) return null;
        return key.length() > 4 ? "…" + key.substring(key.length() - 4) : "…";
    }

    /** 站根规范化：去尾斜杠；保留用户写的 {@code /v1}（由 {@link #endpoint} 兼容）。 */
    public static String normalizeBase(String value) {
        if (value == null || value.isBlank()) return DEFAULT_BASE;
        return value.strip().replaceAll("/+$", "");
    }

    /**
     * 拼端点：base 是站根（{@code https://api.deepseek.com}）→ {@code /v1/tools/search}；
     * 老配置 base 已以 {@code /v1} 结尾 → 不重复拼。
     */
    public static String endpoint(String base, String path) {
        String b = normalizeBase(base);
        String p = path.startsWith("/") ? path : "/" + path;
        if (b.endsWith("/v1") && p.startsWith("/v1/")) p = p.substring(3);
        return b + p;
    }

    public static String normalizeBackends(String csv) {
        if (csv == null || csv.isBlank()) return DEFAULT_BACKENDS;
        var names = new ArrayList<String>();
        for (String raw : csv.split(",")) {
            String n = raw.strip().toLowerCase();
            if (!n.isEmpty() && !names.contains(n)) names.add(n);
        }
        return names.isEmpty() ? DEFAULT_BACKENDS : String.join(",", names);
    }

    /** 后端链列表（顺序即优先级）。 */
    public List<String> backendList() {
        return List.of(backends.split(","));
    }

    /** 凭据清洗单源：剥控制字符与终端括起粘贴残留（见 {@link ApiKeySanitizer}）。 */
    private static String normalize(String value) {
        return ApiKeySanitizer.sanitize(value);
    }
}
