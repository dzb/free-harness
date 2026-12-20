package com.jujin.harness.app.chat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * chat 附件 — 存储（sessions/attachments/{userId}/）+ 文本抽取 + 图片 data URL。
 *
 * <p>两个场景（2026-11-14）：发一份分析报告让 agent 讨论、发行情截图让 agent 讨论。
 * 前者走文本抽取注入 prompt（任何文本 LLM 都可用）；后者走多模态 content parts
 * （OpenAI 兼容形状），模型不支持视觉时由 {@code ChatAgent} 去图降级重试一次。
 *
 * <p>文件是会话历史的衍生物：目录按 userId 隔离，id 由服务端生成（UUID 十六进制），
 * 文件名白名单消毒——id/名均不得参与路径逃逸。落盘经 AtomicWrite 原子替换。
 */
public final class ChatAttachments {

    private static final Logger LOG = LoggerFactory.getLogger(ChatAttachments.class);

    /** 上传体积上限（base64 字符数；~4.5MB 二进制）。 */
    static final int MAX_BASE64_CHARS = 6_000_000;
    /** 每用户附件数上限（超出滚动删最旧）。 */
    static final int MAX_PER_USER = 50;
    /** 文本注入总预算（chars）——附件内容不进会话历史，只在 LLM 调用时注入。 */
    static final int DOC_EXTRACT_BUDGET = 12_000;
    /** 单次请求最多带几张图。 */
    static final int MAX_IMAGES = 3;
    /** docx 的 word/document.xml 解压后上限——防 zip bomb。 */
    static final int MAX_DOCX_XML_BYTES = 20_000_000;
    /** PDF 页数上限——超长 PDF 不进入文本抽取。 */
    static final int MAX_PDF_PAGES = 200;
    /** PDF 抽取文本上限——防高压缩流在 PDFTextStripper 内拼成 GB 级字符串。 */
    static final int MAX_PDF_TEXT_CHARS = 1_000_000;
    /** 单附件读取字节上限（与 docx 解压上限同量级）；超限拒绝读取。 */
    static final int MAX_ATTACHMENT_BYTES = 20_000_000;

    /**
     * kind: image | document；fileKey 为 load 时 NOFOLLOW 属性 fileKey（用于缩小替换竞态，
     * 不承诺完全消除）。非 POSIX（如 Windows）fileKey 为空时回退为 size+mtime+ctime 指纹对象。
     */
    public record Attachment(String id, String name, String mime, String kind, Path path, long size,
                             Object fileKey) {
        public Attachment(String id, String name, String mime, String kind, Path path, long size) {
            this(id, name, mime, kind, path, size, null);
        }
    }

    private record FallbackFileIdentity(long size,
                                        java.nio.file.attribute.FileTime lastModified,
                                        java.nio.file.attribute.FileTime creationTime) {}

    private static Object fileIdentity(java.nio.file.attribute.BasicFileAttributes attrs) {
        Object key = attrs.fileKey();
        if (key != null) return key;
        return new FallbackFileIdentity(attrs.size(), attrs.lastModifiedTime(),
            attrs.creationTime());
    }

    private final Path root;

    /** @param persistDir 会话落盘目录（DataLayout.sessionsDir()；null = 不落盘，测试用） */
    public ChatAttachments(Path persistDir) {
        this.root = persistDir != null ? persistDir.resolve("attachments") : null;
    }

    /** 指定用户附件目录（惰性建目录；规范化后必须仍在 attachments 根内）。 */
    private Path userDir(String userId) throws java.io.IOException {
        Path baseAbs = root.toAbsolutePath().normalize();
        Files.createDirectories(baseAbs);
        Path baseReal = baseAbs.toRealPath();
        Path dir = baseAbs.resolve(ChatSessionStore.safeName(userId)).normalize();
        if (!dir.startsWith(baseAbs) || dir.equals(baseAbs)) {
            throw new IllegalArgumentException("非法用户目录: " + userId);
        }
        Files.createDirectories(dir);
        // 目录本身若是指向根外的 symlink，realpath 会逃逸 → 拒绝（写入/读取都走这里）
        Path real = dir.toRealPath();
        if (Files.isSymbolicLink(dir) || real.equals(baseReal) || !real.startsWith(baseReal)) {
            throw new IllegalArgumentException("用户目录不在附件根内: " + userId);
        }
        // 统一使用 realpath：后续 save/load/rollOldest 都基于真实路径。
        return real;
    }

    /**
     * 保存一个上传附件。
     *
     * @return 附件记录；校验失败抛 IllegalArgumentException（调用方 400）
     */
    public synchronized Attachment save(String userId, String name, String mime, String base64)
            throws java.io.IOException {
        if (root == null) throw new IllegalStateException("附件存储未启用（不落盘模式）");
        ChatSessionStore.safeName(userId);   // 入口守卫（目录参与文件名）
        if (base64 == null || base64.isBlank()) throw new IllegalArgumentException("base64 is required");
        if (base64.length() > MAX_BASE64_CHARS)
            throw new IllegalArgumentException("附件过大（上限约 4.5MB）");
        String safe = sanitizeName(name);
        byte[] bytes = Base64.getDecoder().decode(stripDataUrlPrefix(base64));
        String resolvedMime = mime != null ? mime : guessMime(safe);
        String kind = kindOf(safe, resolvedMime);

        // 图片统一规范化：限制像素/最长边，GIF/WebP/超大截图转 JPEG/PNG。
        // 解码失败保留原样；像素超保护上限抛 IllegalArgumentException（调用方 400）。
        if ("image".equals(kind)) {
            var normalized = ImageInput.normalize(bytes, safe, resolvedMime);
            if (normalized != null) {
                bytes = normalized.bytes();
                safe = ImageInput.replaceExtension(safe, normalized.extension());
                resolvedMime = normalized.mime();
                kind = kindOf(safe, resolvedMime);
            }
        }

        Path dir = userDir(userId);
        rollOldest(dir, MAX_PER_USER - 1);
        String id = UUID.randomUUID().toString().replace("-", "");
        Path file = dir.resolve(id + "-" + safe);
        com.jujin.harness.kernel.AtomicWrite.writeBytes(file, bytes);
        LOG.info("附件入库: {} ({} {}B, user={})", safe, kind, bytes.length, userId);
        return new Attachment(id, safe, resolvedMime, kind, file, bytes.length);
    }

    /** 按 id 取回（须确实存在于该用户目录下——防 id 拼路径越界）。 */
    public Attachment load(String userId, String attachmentId) {
        if (root == null || attachmentId == null) return null;
        Path dir;
        try { dir = userDir(ChatSessionStore.safeName(userId)); } catch (Exception e) { return null; }
        if (!com.jujin.harness.market.DataUtils.isSafeId(attachmentId)) return null;
        Path dirReal;
        try { dirReal = dir.toRealPath(); } catch (Exception e) { return null; }
        try (var files = Files.list(dir)) {
            for (Path f : files.toList()) {
                String n = f.getFileName().toString();
                if (!n.startsWith(attachmentId + "-")) continue;
                // 只认普通文件（不跟随 symlink），且 realpath 必须仍在用户目录内
                if (!Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                Path real = f.toRealPath();
                if (!real.startsWith(dirReal)) continue;
                String rest = n.substring(attachmentId.length() + 1);
                var attrs = Files.readAttributes(real,
                    java.nio.file.attribute.BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile()) continue;
                return new Attachment(attachmentId, rest,
                    guessMime(rest), kindOf(rest, guessMime(rest)), real, attrs.size(),
                    fileIdentity(attrs));
            }
        } catch (Exception e) {
            LOG.debug("附件取回失败 {}: {}", attachmentId, e.getMessage());
        }
        return null;
    }

    /** 批量取回（跳过取不到的，调用方无需为过期 id 失败整单）。 */
    public List<Attachment> load(String userId, List<String> attachmentIds) {
        var out = new ArrayList<Attachment>();
        if (attachmentIds == null) return out;
        for (String id : attachmentIds) {
            var a = load(userId, id);
            if (a != null) out.add(a);
        }
        return out;
    }

    /**
     * 文档类附件 → 纯文本（预算内截断）。不支持的类型返回说明占位——不静默丢弃。
     */
    public static String extractText(Attachment a, int budget) {
        try {
            byte[] bytes = readAllNoFollow(a);
            String name = a.name().toLowerCase();
            String text = null;
            if (name.endsWith(".pdf")) text = pdfText(bytes);
            else if (name.endsWith(".docx")) text = docxText(bytes);
            else if (name.endsWith(".html") || name.endsWith(".htm")) text = htmlText(bytes);
            else if (name.endsWith(".txt") || name.endsWith(".md") || name.endsWith(".csv")
                    || name.endsWith(".json") || name.endsWith(".log") || name.endsWith(".xml")
                    || name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".java")
                    || name.endsWith(".ts") || name.endsWith(".py")) {
                text = new String(bytes, StandardCharsets.UTF_8);
                if (looksBinary(text)) text = null;
            }
            if (text == null)
                return "【附件 " + a.name() + "】（该类型暂不支持文本抽取——请转成 txt/md/pdf 或直接粘贴内容）";
            text = text.strip();
            if (text.isEmpty()) return "【附件 " + a.name() + "】（内容为空）";
            return text.length() > budget
                ? "【附件 " + a.name() + "（超长，截取前 " + budget + " 字符）】\n" + text.substring(0, budget)
                : "【附件 " + a.name() + "】\n" + text;
        } catch (Exception e) {
            LOG.warn("附件抽取失败 {}: {}", a.name(), e.getMessage());
            return "【附件 " + a.name() + "】（读取失败: " + e.getMessage() + "）";
        }
    }

    /** 图片附件 → data URL（多模态 content part 用；mime 缺失按扩展名兜底）。 */
    public static String imageDataUrl(Attachment a) throws java.io.IOException {
        byte[] bytes = readAllNoFollow(a);
        String mime = a.mime() != null && a.mime().startsWith("image/") ? a.mime() : guessMime(a.name());
        if (!mime.startsWith("image/")) mime = "image/png";
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * 缩小 TOCTOU 竞态窗口的读取：一次 NOFOLLOW 打开 + 打开前后 fileKey 校验（与 load 时一致）
     * + 字节上限。拒绝 symlink/非普通/超限/可检测的同路径替换；但本机同用户父目录替换、
     * 原地改写或路径 re-stat 竞态不承诺完全消除（见 docs/file-secret-boundary.md：同用户已具备
     * 读写权限，边界为尽量收窄而非进程内彻底防御）。
     */
    static byte[] readAllNoFollow(Attachment a) throws java.io.IOException {
        if (a == null || a.path() == null) {
            throw new java.io.IOException("附件不可读（空路径）");
        }
        Path p = a.path();
        var before = Files.readAttributes(p,
            java.nio.file.attribute.BasicFileAttributes.class,
            java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile()) {
            throw new java.io.IOException("附件不可读（symlink 或非普通文件）");
        }
        Object beforeId = fileIdentity(before);
        if (a.fileKey() != null && !a.fileKey().equals(beforeId)) {
            throw new java.io.IOException("附件已被替换（fileKey 不一致）");
        }
        java.util.Set<java.nio.file.OpenOption> opts = java.util.Set.of(
            java.nio.file.StandardOpenOption.READ, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        try (var ch = Files.newByteChannel(p, opts)) {
            var after = Files.readAttributes(p,
                java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || !java.util.Objects.equals(
                    beforeId, fileIdentity(after))) {
                throw new java.io.IOException("附件打开期间被替换");
            }
            if (ch.size() > MAX_ATTACHMENT_BYTES) {
                throw new java.io.IOException("附件超过读取上限 " + MAX_ATTACHMENT_BYTES + " 字节");
            }
            var out = new ByteArrayOutputStream();
            var buf = java.nio.ByteBuffer.allocate(8192);
            long total = 0;
            while (true) {
                buf.clear();
                int n = ch.read(buf);
                if (n < 0) break;
                total += n;
                if (total > MAX_ATTACHMENT_BYTES) {
                    throw new java.io.IOException("附件超过读取上限 " + MAX_ATTACHMENT_BYTES + " 字节");
                }
                out.write(buf.array(), 0, n);
            }
            return out.toByteArray();
        }
    }

    // ── 抽取器 ─────────────────────────────────────────────

    private static String pdfText(byte[] bytes) throws java.io.IOException {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            if (doc.getNumberOfPages() > MAX_PDF_PAGES) {
                throw new java.io.IOException("PDF 页数超过上限 " + MAX_PDF_PAGES);
            }
            return new LimitedPdfStripper().getText(doc);
        }
    }

    /** PDFTextStripper 默认把全文拼进 StringWriter；这里在写入阶段就截断。 */
    private static final class LimitedPdfStripper extends PDFTextStripper {
        private int chars;

        @Override
        protected void writeString(String text) throws java.io.IOException {
            if (text == null) return;
            if (text.length() > MAX_PDF_TEXT_CHARS - chars) {
                throw new java.io.IOException("PDF 提取文本超过上限 " + MAX_PDF_TEXT_CHARS);
            }
            chars += text.length();
            super.writeString(text);
        }
    }

    /** docx = zip；word/document.xml 里 </w:p> 段落换行 + 去标签（够用的文本级抽取）。 */
    private static String docxText(byte[] bytes) throws java.io.IOException {
        try (var zip = new java.util.zip.ZipInputStream(new ByteArrayInputStream(bytes))) {
            java.util.zip.ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                if ("word/document.xml".equals(e.getName())) {
                    byte[] xmlBytes = readLimited(zip, MAX_DOCX_XML_BYTES);
                    if (xmlBytes == null) {
                        throw new java.io.IOException(
                            "docx 解压后超过上限 " + MAX_DOCX_XML_BYTES + " 字节");
                    }
                    String xml = new String(xmlBytes, StandardCharsets.UTF_8);
                    return xml.replaceAll("</w:p>", "\n").replaceAll("<[^>]+>", "").trim();
                }
            }
            return null;
        }
    }

    /** 读取上限保护；超限返回 null（不把 zip bomb 展开进堆）。 */
    private static byte[] readLimited(java.io.InputStream in, int max) throws java.io.IOException {
        var out = new ByteArrayOutputStream(Math.min(max, 64 * 1024));
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > max) return null;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String htmlText(byte[] bytes) {
        String html = new String(bytes, StandardCharsets.UTF_8);
        return html.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", "")
            .replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("(?i)</(p|div|tr|h[1-6])>", "\n")
            .replaceAll("(?i)</t[dh]>", "\t").replaceAll("<[^>]+>", "").trim();
    }

    private static boolean looksBinary(String s) {
        if (s.isEmpty()) return false;
        int sample = Math.min(s.length(), 3000);
        int weird = 0;
        for (int i = 0; i < sample; i++) {
            char c = s.charAt(i);
            if (c == 0 || (c < 9 && c != 0) || (c > 13 && c < 32 && c != 27)) weird++;
        }
        return weird * 20 > sample;   // >5% 控制字符视为二进制
    }

    // ── 名称/元数据 ────────────────────────────────────────

    private static final Pattern UNSAFE = Pattern.compile("[^A-Za-z0-9._\\u4e00-\\u9fa5-]+");

    /** 文件名消毒：去路径成分、白名单字符（中文保留）、限长。 */
    static String sanitizeName(String name) {
        if (name == null || name.isBlank()) return "attachment";
        String n = name;
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) n = n.substring(slash + 1);
        if (n.length() > 120) n = n.substring(n.length() - 120);   // 保留尾部（扩展名在尾部）
        n = UNSAFE.matcher(n).replaceAll("_").strip();
        if (n.isBlank()) n = "attachment";
        return n.length() > 80 ? n.substring(n.length() - 80) : n;
    }

    static String kindOf(String name, String mime) {
        if (mime != null && mime.toLowerCase().startsWith("image/")) return "image";
        String n = name.toLowerCase();
        return n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
            || n.endsWith(".gif") || n.endsWith(".webp") || n.endsWith(".bmp")
            || n.endsWith(".jfif") || n.endsWith(".avif") || n.endsWith(".heic")
            ? "image" : "document";
    }

    private static String guessMime(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".jfif")) return "image/jpeg";
        if (n.endsWith(".avif")) return "image/avif";
        if (n.endsWith(".heic")) return "image/heic";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    /** 兼容前端直接回传 data URL 的形态。 */
    private static String stripDataUrlPrefix(String s) {
        int i = s.indexOf("base64,");
        return i >= 0 ? s.substring(i + "base64,".length()) : s;
    }

    /** 每用户附件数滚动上限（超出删最旧）。 */
    private void rollOldest(Path dir, int keep) throws java.io.IOException {
        try (var files = Files.list(dir)) {
            var sorted = files.filter(Files::isRegularFile)
                .sorted(java.util.Comparator.comparingLong(f -> {
                    try { return Files.getLastModifiedTime(f).toMillis(); }
                    catch (Exception e) { return 0L; }
                })).toList();
            int over = sorted.size() - keep;
            for (int i = 0; i < over; i++) {
                try { Files.deleteIfExists(sorted.get(i)); } catch (Exception ignored) { }
            }
        }
    }
}
