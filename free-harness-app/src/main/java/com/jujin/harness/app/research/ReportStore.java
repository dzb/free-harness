package com.jujin.harness.app.research;

import com.jujin.harness.kernel.DataLayout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 研究导出 — 把对话/简报里的 markdown 落成可下载的报告文件。
 *
 * <p>路径：{@code $HARNESS_DATA_DIR/outputs/reports/{id}.md}（用户级，每日 04:00 cleanup
 * 会按 outputs 规则清理过期文件）。id 只允许固定时间戳格式，路由按 id 读文件，
 * 任何 {@code ..}、斜杠或任意扩展名都在入口拒绝（防路径穿越）。
 *
 * <p>只支持 Markdown：PDF 需要额外渲染依赖，当前不引入；Markdown 可直接在 WebUI/TUI
 * 预览，也可自行转 PDF。
 */
public final class ReportStore {

    private static final Pattern ID = Pattern.compile("\\d{8}-\\d{6}-\\d{3}(-[A-Za-z0-9]{1,16})?");
    private static final DateTimeFormatter ID_FMT =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneId.of("Asia/Shanghai"));

    private final Path dir;

    @com.jujin.freeway.ioc.annotation.Inject
    public ReportStore() { this(DataLayout.dataRoot().resolve("outputs/reports")); }

    /** 单测构造。 */
    public ReportStore(Path dir) {
        this.dir = dir;
        try { Files.createDirectories(dir); } catch (Exception ignored) { }
    }

    /** 导出元信息（列表用）。 */
    public record ReportMeta(String id, String title, String createdAt, long size) {}

    public Map<String, Object> save(String code, String title, String markdown) throws IOException {
        String body = markdown == null ? "" : markdown.strip();
        if (body.isEmpty()) throw new IllegalArgumentException("markdown 为空");
        if (body.length() > 200_000) throw new IllegalArgumentException("报告过长（上限 20 万字符）");
        String safeCode = code != null && code.matches("\\d{6}") ? "-" + code : "";
        String base = ID_FMT.format(Instant.now()) + safeCode;
        String titleText = title == null ? "" : title.strip();
        if (!body.startsWith("# ") && !titleText.isEmpty()) body = "# " + titleText + "\n\n" + body;
        String id = null;
        for (int i = 0; i < 10 && id == null; i++) {
            String candidate = i == 0 ? base : base + "-" + i;
            try {
                Files.writeString(file(candidate), body + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW);
                id = candidate;
            } catch (java.nio.file.FileAlreadyExistsException e) {
                // 同一毫秒重复导出 — 加后缀重试
            }
        }
        if (id == null) throw new IOException("报告文件名冲突，请稍后重试");
        return Map.of(
            "id", id,
            "title", titleText.isEmpty() ? firstTitle(body) : titleText,
            "url", "/api/reports/" + id,
            "path", file(id).toAbsolutePath().toString(),
            "size", body.length());
    }

    public List<ReportMeta> list(int limit) {
        var out = new ArrayList<ReportMeta>();
        if (!Files.isDirectory(dir)) return out;
        try (var files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".md")).toList()) {
                try {
                    String id = f.getFileName().toString().replace(".md", "");
                    if (!ID.matcher(id).matches()) continue;
                    String body = Files.readString(f, StandardCharsets.UTF_8);
                    out.add(new ReportMeta(id, firstTitle(body),
                        Files.getLastModifiedTime(f).toInstant().toString(),
                        Files.size(f)));
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
        out.sort(Comparator.comparing(ReportMeta::createdAt).reversed());
        int max = Math.max(1, Math.min(100, limit));
        return out.size() <= max ? out : out.subList(0, max);
    }

    /** 按 id 定位；非法 id 一律视为不存在。 */
    public Optional<Path> resolve(String id) {
        if (id == null || !ID.matcher(id).matches()) return Optional.empty();
        Path f = file(id);
        return Files.isRegularFile(f) ? Optional.of(f) : Optional.empty();
    }

    private Path file(String id) {
        return dir.resolve(id + ".md");
    }

    private static String firstTitle(String body) {
        for (String line : body.split("\n", 5)) {
            String s = line.strip();
            if (s.startsWith("# ")) return s.substring(2).strip();
            if (!s.isEmpty()) return s.length() <= 60 ? s : s.substring(0, 60) + "…";
        }
        return "未命名报告";
    }
}
