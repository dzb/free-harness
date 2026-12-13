package com.jujin.harness.infra.web;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.http.HttpClientFacade;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Web 抓取服务 — 双通道：DeepSeek Fetch（服务端抓，免 SSRF/反爬顾虑）为主，
 * 本地 HttpClientFacade 直连为兜底（带 SSRF 守卫）。
 *
 * <p>吸收自 Tianshu `web-fetch/fetch-core.ts` 的管线骨架与 `net/ssrf.ts` 的守卫，
 * 与 solon-ai `WebfetchTalent` 的输出约定（正文 + 元数据行）。本地渲染（Playwright）
 * 割舍——SPA/反爬页由 DeepSeek Fetch 服务端覆盖。</p>
 */
public final class WebFetchService {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(WebFetchService.class);

    public static final int MAX_CHARS = 50_000;
    private static final int MAX_RESPONSE_BYTES = 5 * 1024 * 1024; // solon-ai 同值
    private static final Pattern HTML_TITLE_RE = Pattern.compile(
        "<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    public record FetchResult(String title, String content, long bytes, String via, boolean fromCache) {}

    private final HttpClientFacade http;
    private final String deepseekApiKey;
    private final String deepseekBase;
    private final EgressPolicy egress;

    public WebFetchService(HttpClientFacade http, String deepseekApiKey, String deepseekBase) {
        this(http, deepseekApiKey, deepseekBase, EgressPolicy.publicPolicy());
    }

    public WebFetchService(HttpClientFacade http, String deepseekApiKey, String deepseekBase,
                           EgressPolicy egress) {
        this.egress = egress != null ? egress : EgressPolicy.publicPolicy();
        this.http = http;
        this.deepseekApiKey = deepseekApiKey != null && !deepseekApiKey.isBlank() ? deepseekApiKey : null;
        this.deepseekBase = (deepseekBase != null && !deepseekBase.isBlank()
            ? deepseekBase.strip().replaceAll("/+$", "") : "https://api.deepseek.com");
    }

    /**
     * 抓取单个 URL。通道序：DeepSeek Fetch（可用时）→ 本地直连（SSRF 校验后）。
     * 内容统一截断到 {@link #MAX_CHARS}。
     */
    public FetchResult fetch(String url, long timeoutMs) throws Exception {
        // allowlist 先判：被策略拒绝时不做 DNS（也不能把“拒绝”变成 SSRF/解析错误）。
        egress.check(url, EgressPolicy.Purpose.WEB_FETCH);
        // 只解析一次：本地直连必须固定这个 IP，不能让 HttpClient 再解析一次（DNS rebinding）。
        var target = SsrfGuard.resolvePublic(url);  // 双通道共用 URL 白名单语义
        if (deepseekApiKey != null) {
            try {
                return fetchViaDeepSeek(url, timeoutMs);
            } catch (Exception e) {
                // 服务端抓取被目标站拒绝(403)/无内容(404)时落穿本地直连——
                // 轮次 3 修复 H4：落穿可接受但必须留痕（key 失效/配额耗尽时此前零日志）
                LOG.warn("deepseek fetch failed, falling back to direct: {} ({})",
                    com.jujin.harness.kernel.SecretRedactor.redact(e.getMessage()),
                    com.jujin.harness.kernel.SecretRedactor.urlForLog(url));
            }
        }
        return fetchDirect(target, timeoutMs);
    }

    /** DeepSeek 服务端抓取：返回 markdown 正文，无 SSRF 暴露面。 */
    private FetchResult fetchViaDeepSeek(String url, long timeoutMs) throws Exception {
        String body = JsonUtils.toJson(Map.of("url", url));
        var req = java.net.http.HttpRequest.newBuilder()
            .uri(java.net.URI.create(SearchCredentials.endpoint(deepseekBase, "/v1/tools/fetch")))
            .timeout(java.time.Duration.ofMillis(Math.max(1_000, timeoutMs)))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + deepseekApiKey)
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
        var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IllegalStateException("fetch HTTP " + resp.statusCode());
        JsonObject obj = JsonUtils.parseObject(resp.body());
        if (obj == null) throw new IllegalStateException("empty fetch response");
        String content = obj.getString("content");
        if (content == null || content.isBlank()) throw new IllegalStateException("no content");
        return new FetchResult(
            stripTrailingReplacement(orTitle(obj.getString("title"), url)),
            truncate(stripTrailingReplacement(content)), content.length(), "deepseek-fetch", false);
    }

    /** 本地直连兜底：固定 IP（防 DNS rebinding）+ 体积上限 + HTML→文本。 */
    private FetchResult fetchDirect(SsrfGuard.Target target, long timeoutMs) throws Exception {
        int timeout = (int) Math.max(1_000, timeoutMs);
        var resp = PinnedHttpFetcher.get(target, timeout, MAX_RESPONSE_BYTES);
        String url = target.uri().toString();
        if (resp.status() != 200) throw new IllegalStateException("HTTP " + resp.status());
        byte[] raw = resp.body();
        if (raw.length > MAX_RESPONSE_BYTES) throw new IllegalStateException("响应超 5MB 上限");

        String contentType = resp.header("content-type") == null ? "" : resp.header("content-type");
        // 2026-11-22 实机：部分站点（mem.gov.cn）无视 Accept-Encoding 一律回 gzip，且不给
        // Content-Encoding —— 压缩字节被当文本解码成垃圾，启发式还会把它"救"成 GB18030。
        // 解压只在本服务内做，不改 HttpClientFacade（market 的大量客户端共用它）。
        var body = maybeDecompress(raw,
            resp.header("content-encoding") == null ? "" : resp.header("content-encoding"));
        if (body.data().length > MAX_RESPONSE_BYTES) {
            throw new IllegalStateException("解压后超 5MB 上限");
        }
        byte[] rawBytes = body.data();
        String text;
        if (contentType.contains("json")) {
            // JSON 规范就是 UTF-8：走 original channel，不做 charset 猜测/启发式
            text = new String(rawBytes, StandardCharsets.UTF_8);
            return new FetchResult(orTitle(null, url),
                truncate(stripTrailingReplacement(text)), rawBytes.length, "direct-json", false);
        }
        var decoded = decodeText(rawBytes, contentType);
        LOG.info("web_fetch {} charset={} (来源={}, gzip={})",
            com.jujin.harness.kernel.SecretRedactor.urlForLog(url), decoded.charset(),
            decoded.source(), body.decompressed() ? "yes" : "no");
        if (decoded.binarySkipped()) {
            LOG.warn("web_fetch {} 疑似压缩/二进制内容（Content-Encoding='{}'），"
                + "跳过 GB18030 启发式——请检查响应是否未解压",
                com.jujin.harness.kernel.SecretRedactor.urlForLog(url), body.encoding());
        }
        text = decoded.text();
        String extracted = contentType.contains("html") ? htmlToText(text) : text.strip();
        if (extracted.isBlank()) throw new IllegalStateException("无可提取正文");
        String title = htmlToTitle(text);
        return new FetchResult(stripTrailingReplacement(orTitle(title, url)),
            truncate(stripTrailingReplacement(extracted)), rawBytes.length, "direct", false);
    }

    // ── HTML → 文本（最小转换，吸收 solon-ai WebfetchTalent 的 text 语义）──

    private static final Pattern SCRIPT_STYLE_RE = Pattern.compile(
        "<(script|style)[^>]*>.*?</\\1>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern BLOCK_TAG_RE = Pattern.compile(
        "</?(p|div|br|h[1-6]|li|tr|table|section|article)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_RE = Pattern.compile("<[^>]+>");

    static String htmlToText(String html) {
        String s = SCRIPT_STYLE_RE.matcher(html).replaceAll(" ");
        s = BLOCK_TAG_RE.matcher(s).replaceAll("\n");
        s = TAG_RE.matcher(s).replaceAll("");
        s = s.replace("&nbsp;", " ").replace("&amp;", "&")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'");
        // 压缩空行
        s = s.replaceAll("[ \\t]+", " ").replaceAll("\\n{3,}", "\n\n");
        return s.strip();
    }

    static String htmlToTitle(String html) {
        var m = HTML_TITLE_RE.matcher(html);
        if (m.find()) {
            String t = TAG_RE.matcher(m.group(1)).replaceAll("").strip();
            return t.length() > 200 ? t.substring(0, 200) : t;
        }
        return null;
    }

    // ── 编码判定（2026-11-21 实机：新浪页无 charset 声明、实际 GBK → 全页乱码）──

    /** 判定阈值：替换字符超过此数（或占正文 >0.1%）才尝试用 GB18030 重解。 */
    static final int REPLACEMENT_MIN_COUNT = 5;
    /** 每字符的占比分母（0.1%）：count * 1000 > length 即触发。 */
    static final int REPLACEMENT_RATIO_DENOM = 1000;
    /** HTML meta 只在前 2KB 里找（规范允许声明位置有限，且避免把正文里的字样当声明）。 */
    static final int META_SCAN_BYTES = 2048;

    private static final java.nio.charset.Charset GB18030 = java.nio.charset.Charset.forName("GB18030");
    private static final Pattern CHARSET_RE =
        Pattern.compile("charset\\s*=\\s*[\"']?\\s*([A-Za-z0-9_\\-]+)", Pattern.CASE_INSENSITIVE);

    /** 二进制/压缩内容的护栏阈值：控制字节占比超过 2% 即判为"不是文本"。 */
    static final int BINARY_CONTROL_PERCENT = 2;

    /**
     * 解码结果（charset/source 供日志与测试观测）。
     *
     * @param binarySkipped 因"疑似压缩/二进制"而跳过 GB18030 启发式（调用方据此打 WARN）
     */
    record DecodedText(String text, String charset, String source, boolean binarySkipped) {}

    /**
     * 编码判定链（命中即停）：
     * <ol>
     *   <li>响应头 {@code charset=xxx}</li>
     *   <li>BOM（UTF-8 / UTF-16LE / UTF-16BE）——权威，跳过启发式</li>
     *   <li>HTML meta 前 2KB 的 {@code charset=xxx}（按 ISO-8859-1 解前缀再正则，
     *       {@code <meta charset>} 与 {@code <meta http-equiv>} 两种写法都覆盖）</li>
     *   <li>默认 UTF-8</li>
     * </ol>
     * 然后兜底启发式：解出的正文里替换字符（U+FFFD）超过阈值（>5 个或占比 >0.1%）时，
     * 用 <b>GB18030</b>（GB2312/GBK 超集）重解，取替换字符更少的一侧。纯 ASCII / 正常
     * UTF-8 页面替换字符为 0，不会触发重解；疑似压缩/二进制内容（见 {@link #looksBinary}）
     * 直接跳过启发式，避免把垃圾"救"成正文。
     */
    static DecodedText decodeText(byte[] raw, String contentType) {
        java.nio.charset.Charset cs = charsetFromHeader(contentType);
        String source = "header";
        int skip = 0;
        if (cs == null) {
            var bom = bomCharset(raw);
            if (bom != null) {
                cs = bom.charset();
                skip = bom.length();
                source = "bom";
            }
        }
        if (cs == null) {
            cs = charsetFromMeta(raw);
            if (cs != null) source = "meta";
        }
        if (cs == null) {
            cs = StandardCharsets.UTF_8;
            source = "fallback-utf8";
        }
        String text = new String(raw, skip, raw.length - skip, cs);
        boolean binarySkipped = false;
        if (!"bom".equals(source) && !cs.name().startsWith("UTF-16")) {
            int bad = replacementCount(text);
            if (bad > REPLACEMENT_MIN_COUNT
                    || bad * (long) REPLACEMENT_RATIO_DENOM > Math.max(1, text.length())) {
                // 护栏：heuristic 的前提是"这是文本、只是编码猜错"。对压缩/二进制内容它只会
                // 随机赢一次，然后把问题藏起来（mem.gov.cn 那次误导性日志的成因）→ 直接跳过。
                if (looksBinary(raw, skip)) {
                    binarySkipped = true;
                } else {
                    String alt = new String(raw, skip, raw.length - skip, GB18030);
                    if (replacementCount(alt) < bad) {
                        text = alt;
                        cs = GB18030;
                        source = "heuristic-redecode";
                    }
                }
            }
        }
        return new DecodedText(text, cs.name(), source, binarySkipped);
    }

    /**
     * "这不是文本"的判据：gzip 魔数直接命中；或控制字节（{@code <0x09}、{@code 0x0E–0x1F}，
     * 即排除 TAB/LF/VT/FF/CR）占比超过 {@value #BINARY_CONTROL_PERCENT}%。
     */
    static boolean looksBinary(byte[] raw, int skip) {
        int n = raw.length - skip;
        if (n <= 0) return false;
        if (n >= 2 && (raw[skip] & 0xFF) == 0x1F && (raw[skip + 1] & 0xFF) == 0x8B) return true;
        int suspicious = 0;
        int sample = Math.min(n, 64 * 1024);   // 大页面只看前 64KB，够且有界
        for (int i = skip; i < skip + sample; i++) {
            int b = raw[i] & 0xFF;
            if (b < 0x09 || (b >= 0x0E && b <= 0x1F)) suspicious++;
        }
        return suspicious * 100L > (long) sample * BINARY_CONTROL_PERCENT;
    }

    /** 解压结果（encoding 是响应头原值，供日志/测试观测）。 */
    record Decompressed(byte[] data, boolean decompressed, String encoding) {}

    /**
     * 按 {@code Content-Encoding}（gzip/deflate）解压；**头缺失时按 gzip 魔数兜底**
     * （实测 mem.gov.cn 就是头也不给）。解压失败（半截/损坏）→ 保留原始字节并 WARN，
     * 不把整次 fetch 变成异常。
     */
    static Decompressed maybeDecompress(byte[] raw, String contentEncoding) {
        String enc = contentEncoding == null ? "" : contentEncoding.strip().toLowerCase();
        boolean byHeaderGzip = enc.contains("gzip") || enc.contains("x-gzip");
        boolean byHeaderDeflate = enc.contains("deflate");
        boolean byMagic = raw.length >= 2 && (raw[0] & 0xFF) == 0x1F && (raw[1] & 0xFF) == 0x8B;
        if (!byHeaderGzip && !byHeaderDeflate && !byMagic) {
            return new Decompressed(raw, false, enc);
        }
        if (byHeaderGzip || (enc.isEmpty() && byMagic)) {
            try {
                return new Decompressed(gunzip(raw), true, enc.isEmpty() ? "gzip(by-magic)" : enc);
            } catch (Exception e) {
                LOG.warn("web_fetch 解压失败（{}），保留原始字节继续: {}", enc,
                    com.jujin.harness.kernel.SecretRedactor.redact(e.getMessage()));
                return new Decompressed(raw, false, enc);
            }
        }
        // deflate：先 zlib 包装，失败再按 raw deflate 试一次
        try {
            return new Decompressed(inflate(raw, false), true, enc);
        } catch (Exception first) {
            try {
                return new Decompressed(inflate(raw, true), true, enc + "(raw)");
            } catch (Exception e) {
                LOG.warn("web_fetch 解压失败（{}），保留原始字节继续: {}", enc,
                    com.jujin.harness.kernel.SecretRedactor.redact(e.getMessage()));
                return new Decompressed(raw, false, enc);
            }
        }
    }

    private static byte[] gunzip(byte[] raw) throws java.io.IOException {
        try (var in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(raw))) {
            return readCapped(in);
        }
    }

    private static byte[] inflate(byte[] raw, boolean rawDeflate) throws java.io.IOException {
        try (var in = new java.util.zip.InflaterInputStream(new java.io.ByteArrayInputStream(raw),
                new java.util.zip.Inflater(rawDeflate))) {
            return readCapped(in);
        }
    }

    /** 解压上限与响应上限一致（防 zip bomb）。 */
    private static byte[] readCapped(java.io.InputStream in) throws java.io.IOException {
        var out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > MAX_RESPONSE_BYTES) {
                throw new java.io.IOException("解压后超 " + MAX_RESPONSE_BYTES + " 字节");
            }
        }
        return out.toByteArray();
    }

    private static java.nio.charset.Charset charsetFromHeader(String contentType) {
        if (contentType == null || contentType.isBlank()) return null;
        var m = CHARSET_RE.matcher(contentType);
        return m.find() ? charsetOrNull(m.group(1)) : null;
    }

    /** 前 2KB 按 ISO-8859-1 解码后找 meta 声明（不能先按 UTF-8 解：GBK 页面会解出替换字符）。 */
    private static java.nio.charset.Charset charsetFromMeta(byte[] raw) {
        int n = Math.min(raw.length, META_SCAN_BYTES);
        String head = new String(raw, 0, n, StandardCharsets.ISO_8859_1);
        var m = CHARSET_RE.matcher(head);
        return m.find() ? charsetOrNull(m.group(1)) : null;
    }

    private record Bom(java.nio.charset.Charset charset, int length) {}

    private static Bom bomCharset(byte[] raw) {
        if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB
                && (raw[2] & 0xFF) == 0xBF) {
            return new Bom(StandardCharsets.UTF_8, 3);
        }
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
            return new Bom(StandardCharsets.UTF_16LE, 2);
        }
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
            return new Bom(StandardCharsets.UTF_16BE, 2);
        }
        return null;
    }

    private static java.nio.charset.Charset charsetOrNull(String name) {
        try {
            return java.nio.charset.Charset.forName(name);
        } catch (Exception e) {
            return null;
        }
    }

    /** 解码后的替换字符（U+FFFD）个数——乱码的直接度量。 */
    static int replacementCount(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\uFFFD') n++;
        }
        return n;
    }

    /**
     * 截断到 {@link #MAX_CHARS} 个**码点**。
     *
     * <p>不能用 {@code substring(0, MAX_CHARS)}：那是按 UTF-16 char 切，切点落在代理对中间
     * 会留下一个孤立代理，渲染成 U+FFFD（正文末尾莫名多一个 {@code �}）。中文公告里夹 emoji /
     * 生僻字很常见，这是能真实触发的。
     */
    static String truncate(String s) {
        int codePoints = s.codePointCount(0, s.length());
        if (codePoints <= MAX_CHARS) return s;
        int end = s.offsetByCodePoints(0, MAX_CHARS);
        return s.substring(0, end) + "\n\n[... 已截断至 " + MAX_CHARS + " 字符]";
    }

    /**
     * 剥掉正文/标题**末尾**的替换字符（U+FFFD）及其两侧空白。
     *
     * <p>服务端抓取（deepseek-fetch）返回的 markdown 末尾偶尔带一个坏字节解出的 {@code �}
     * （实测 pbc.gov.cn）。只在末尾剥——**中间的 U+FFFD 必须保留**，那是真实的解码损坏，
     * 悄悄抹掉会让用户以为正文完整。
     */
    static String stripTrailingReplacement(String s) {
        if (s == null || s.isEmpty()) return s;
        int end = s.length();
        while (end > 0) {
            int cp = s.codePointBefore(end);
            if (cp == 0xFFFD || Character.isWhitespace(cp)) {
                end -= Character.charCount(cp);
            } else {
                break;
            }
        }
        return end == s.length() ? s : s.substring(0, end);
    }

    private static String orTitle(String t, String url) {
        return (t != null && !t.isBlank()) ? t : url;
    }
}
