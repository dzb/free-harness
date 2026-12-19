package com.jujin.harness.app.chat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** chat 附件 — 存储消毒/滚动清理/文本抽取/docx-mp4 不支持占位。 */
class ChatAttachmentsTest {

    @TempDir
    Path dir;

    @AfterEach
    void clearSandbox() {
        System.clearProperty("harness.data.dir");
    }

    private ChatAttachments store() {
        System.setProperty("harness.data.dir", dir.toString());
        return new ChatAttachments(dir.resolve("sessions"));
    }

    private static String b64(String content) {
        return Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void saveLoadRoundTripAndSanitization() throws Exception {
        var s = store();
        var a = s.save("userA", "../../etc/passwd 报告.md", "text/markdown", b64("# 茅台分析\n盈利稳健"));
        assertTrue(a.name().contains("报告.md"), "中文保留: " + a.name());
        assertFalse(a.name().contains("/"), "路径成分必须剥掉");
        assertFalse(a.name().contains("\\"), "Windows 分隔符同样必须剥掉");
        assertEquals("document", a.kind());

        // Windows 反斜杠路径注入：剥成纯文件名，且不得逃出 user 目录
        var win = s.save("userA", "..\\..\\windows\\system32\\evil.md", "text/markdown", b64("# x"));
        assertEquals("evil.md", win.name());
        assertEquals(dir.resolve("sessions").resolve("attachments").resolve("userA").toRealPath(),
            win.path().getParent(), "附件必须落在该用户目录内（realpath）");

        var loaded = s.load("userA", a.id());
        assertNotNull(loaded);
        assertEquals(a.id(), loaded.id());

        // 他人/随机 id 取不到
        assertNull(s.load("userB", a.id()));
        assertNull(s.load("userA", "nonexistent0000"));
        // 非法 id（路径注入形态）取不到
        assertNull(s.load("userA", "../../etc/passwd"));

        var text = ChatAttachments.extractText(loaded, 1000);
        assertTrue(text.contains("茅台分析"), "md 抽取应还原内容: " + text);
    }

    @Test
    void dotDotUserIdCannotEscapeAttachments() throws Exception {
        var s = store();
        Path sessions = dir.resolve("sessions");
        Files.createDirectories(sessions);
        Path victim = sessions.resolve("victim.session");
        Files.writeString(victim, "must-not-be-deleted");

        assertThrows(IllegalArgumentException.class,
            () -> s.save("..", "x.txt", "text/plain", b64("x")),
            "userId=.. 必须在入口被拒绝");
        assertTrue(Files.exists(victim), "不得进入 sessions 根目录执行滚动删除");
        assertFalse(Files.exists(dir.resolve("attachments")), "不得创建越界目录");
    }

    @Test
    void oversizeUploadRejected() {
        var s = store();
        char[] big = new char[ChatAttachments.MAX_BASE64_CHARS + 1];
        java.util.Arrays.fill(big, 'A');
        assertThrows(IllegalArgumentException.class,
            () -> s.save("userA", "big.png", "image/png", new String(big)));
    }

    @Test
    void uploadedImagesAreNormalizedBeforeStorage() throws Exception {
        BufferedImage wide = new BufferedImage(2600, 900, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = wide.createGraphics();
        try { g.setColor(Color.BLUE); g.fillRect(0, 0, 2600, 900); }
        finally { g.dispose(); }
        var png = new ByteArrayOutputStream();
        ImageIO.write(wide, "png", png);

        var s = store();
        var a = s.save("userA", "超宽截图.png", "image/png",
            Base64.getEncoder().encodeToString(png.toByteArray()));
        assertEquals("image", a.kind());
        assertEquals("image/jpeg", a.mime(), "超大不透明图应转 JPEG");
        assertTrue(a.name().endsWith(".jpg"), a.name());
        var dataUrl = ChatAttachments.imageDataUrl(a);
        assertTrue(dataUrl.startsWith("data:image/jpeg;base64,"), dataUrl.substring(0, 30));

        var loaded = s.load("userA", a.id());
        assertNotNull(loaded);
        assertEquals("image/jpeg", loaded.mime(), "重新加载仍应识别为 JPEG");
    }

    @Test
    void rollOldestKeepsCap() throws Exception {
        var s = store();
        for (int i = 0; i < ChatAttachments.MAX_PER_USER + 3; i++) {
            s.save("userA", "f" + i + ".txt", "text/plain", b64("x" + i));
        }
        try (var files = Files.list(dir.resolve("sessions/attachments/userA"))) {
            assertEquals(ChatAttachments.MAX_PER_USER, files.count(), "超出应滚动删最旧");
        }
    }

    @Test
    void docxAndHtmlExtraction() throws Exception {
        var s = store();
        // docx = zip(word/document.xml)
        var xml = "<?xml version=\"1.0\"?><w:document xmlns:w=\"w\"><w:body>"
            + "<w:p><w:r><w:t>2026年三季报摘要</w:t></w:r></w:p>"
            + "<w:p><w:r><w:t>营收同比增长12%</w:t></w:r></w:p></w:body></w:document>";
        var zipBytes = new ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(zipBytes)) {
            zos.putNextEntry(new ZipEntry("word/document.xml"));
            zos.write(xml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        var docx = s.save("userA", "报告.docx",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            Base64.getEncoder().encodeToString(zipBytes.toByteArray()));
        var text = ChatAttachments.extractText(docx, 5000);
        assertTrue(text.contains("2026年三季报摘要"), "docx 段落抽取: " + text);
        assertTrue(text.contains("营收同比增长12%"));

        var html = s.save("userA", "报告.html", "text/html",
            b64("<html><head><style>body{color:red}</style></head><body><p>净利润 8亿</p><table><tr><td>ROE</td><td>15%</td></tr></table></body></html>"));
        var h = ChatAttachments.extractText(html, 5000);
        assertTrue(h.contains("净利润 8亿"), "html 去标签: " + h);
        assertTrue(h.contains("ROE"), "表格单元格保留: " + h);
        assertFalse(h.contains("color:red"), "style 内容不进正文");
    }

    @Test
    void docxZipBombIsRejectedByUncompressedCap() throws Exception {
        var s = store();
        var xml = "<w:document><w:body><w:p><w:r><w:t>"
            + "x".repeat(ChatAttachments.MAX_DOCX_XML_BYTES + 1)
            + "</w:t></w:r></w:p></w:body></w:document>";
        var zipBytes = new ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(zipBytes)) {
            zos.putNextEntry(new ZipEntry("word/document.xml"));
            zos.write(xml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        var docx = s.save("userA", "bomb.docx",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            Base64.getEncoder().encodeToString(zipBytes.toByteArray()));
        String text = ChatAttachments.extractText(docx, 1000);
        assertTrue(text.contains("读取失败"), "超限应显式失败而不是展开: " + text);
    }

    @Test
    void unsupportedAndBinaryGetPlaceholder() throws Exception {
        var s = store();
        var bin = s.save("userA", "raw.mp4", "video/mp4",
            Base64.getEncoder().encodeToString(new byte[]{0, 1, 2, 3}));
        assertEquals("document", bin.kind());
        var note = ChatAttachments.extractText(bin, 100);
        assertTrue(note.contains("暂不支持文本抽取"), "不静默丢弃: " + note);

        // 二进制伪装 txt → 控制字符探测
        var fake = s.save("userA", "fake.txt", "text/plain",
            Base64.getEncoder().encodeToString(new byte[]{0x00, 0x01, 0x02, 0x03, 0x04, 0x00, 0x01}));
        assertTrue(ChatAttachments.extractText(fake, 100).contains("读取失败")
            || ChatAttachments.extractText(fake, 100).contains("暂不支持"),
            "二进制不入正文");
    }

    @Test
    void imageKindAndDataUrl() throws Exception {
        var s = store();
        var png = s.save("userA", "截图.png", "image/png",
            Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 'P', 'N', 'G'}));
        assertEquals("image", png.kind());
        var url = ChatAttachments.imageDataUrl(png);
        assertTrue(url.startsWith("data:image/png;base64,"), url);
        // mime 缺失时按扩展名兜底
        var noMime = s.save("userA", "图.jpg", null,
            Base64.getEncoder().encodeToString(new byte[]{'J', 'P', 'G'}));
        assertTrue(ChatAttachments.imageDataUrl(noMime).startsWith("data:image/jpeg;base64,"));
        assertEquals("image", noMime.kind());
    }

    @Test
    void batchLoadSkipsMissing() throws Exception {
        var s = store();
        var a = s.save("userA", "a.txt", "text/plain", b64("A"));
        var b = s.save("userA", "b.txt", "text/plain", b64("B"));
        List<ChatAttachments.Attachment> got = s.load("userA",
            List.of(a.id(), "missing0000000", b.id()));
        assertEquals(2, got.size());
    }

    @Test
    void atomicReadRejectsSymlinkReplacementAndOversize() throws Exception {
        var s = store();
        var saved = s.save("userA", "note.txt", "text/plain", b64("hello-atomic"));
        var loaded = s.load("userA", saved.id());
        assertNotNull(loaded);
        assertNotNull(loaded.fileKey(), "load 应记录 fileKey");
        assertTrue(ChatAttachments.extractText(loaded, 1000).contains("hello-atomic"));

        // 正常图片读取
        var img = s.save("userA", "pic.png", "image/png", b64("not-real-png-but-dataurl"));
        var imgLoaded = s.load("userA", img.id());
        assertTrue(ChatAttachments.imageDataUrl(imgLoaded).startsWith("data:image/png;base64,"));

        // symlink 拒绝
        Path realFile = dir.resolve("outside.txt");
        Files.writeString(realFile, "outside", StandardCharsets.UTF_8);
        Path link = dir.resolve("link.txt");
        Files.createSymbolicLink(link, realFile);
        var symlinkAtt = new ChatAttachments.Attachment("x", "link.txt", "text/plain",
            "document", link, Files.size(realFile));
        assertThrows(java.io.IOException.class, () -> ChatAttachments.imageDataUrl(symlinkAtt));
        assertTrue(ChatAttachments.extractText(symlinkAtt, 100)
            .contains("读取失败"), "symlink 抽取应返回既有失败占位");

        // 同路径替换（fileKey 变化）：读出必须拒绝，不能读新文件
        Path target = loaded.path();
        Path replacement = target.resolveSibling("replacement.tmp");
        Files.writeString(replacement, "evil-replacement", StandardCharsets.UTF_8);
        Files.move(replacement, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertThrows(java.io.IOException.class, () -> ChatAttachments.readAllNoFollow(loaded),
            "文件替换后 fileKey 不一致必须拒绝");

        // 超限：稀疏文件 setLength 超过 MAX_ATTACHMENT_BYTES
        Path big = dir.resolve("big.bin");
        try (var raf = new java.io.RandomAccessFile(big.toFile(), "rw")) {
            raf.setLength(ChatAttachments.MAX_ATTACHMENT_BYTES + 1L);
        }
        var bigAtt = new ChatAttachments.Attachment("b", "big.bin", "application/octet-stream",
            "document", big, big.toFile().length());
        assertThrows(java.io.IOException.class, () -> ChatAttachments.readAllNoFollow(bigAtt),
            "超过字节上限必须拒绝");
    }
}
