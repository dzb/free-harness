package com.jujin.harness.app.chat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

/** TOCTOU 独立回归：ChatAttachments load 后安全读取、symlink/替换/超限拒绝、旧 6 参兼容。 */
class B6ToctouAttachmentsRegressionTest {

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

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void normalTextAndImageReadFromLoadedAttachmentAndLegacySixArgCtorCompatible()
            throws Exception {
        var s = store();
        var textSaved = s.save("userA", "note.txt", "text/plain", b64("hello-toctou"));
        var text = s.load("userA", textSaved.id());
        assertNotNull(text);
        assertNotNull(text.fileKey(), "load 应记录 fileKey");
        assertEquals(textSaved.id(), text.id());
        assertTrue(ChatAttachments.extractText(text, 1000).contains("hello-toctou"));

        byte[] imgBytes = new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
        var imgSaved = s.save("userA", "pic.png", "image/png",
            Base64.getEncoder().encodeToString(imgBytes));
        var img = s.load("userA", imgSaved.id());
        assertNotNull(img);
        assertNotNull(img.fileKey());
        var url = ChatAttachments.imageDataUrl(img);
        assertTrue(url.startsWith("data:image/png;base64,"), url);
        var decoded = Base64.getDecoder().decode(url.substring(url.indexOf(',') + 1));
        assertTrue(decoded.length > 0);

        // 旧 6 参 Attachment 构造：fileKey=null，仍可正常读取文本/图片。
        var legacyText = new ChatAttachments.Attachment("legacy-t", "note.txt", "text/plain",
            "document", text.path(), Files.size(text.path()));
        assertNull(legacyText.fileKey());
        assertTrue(ChatAttachments.extractText(legacyText, 1000).contains("hello-toctou"));
        var legacyImg = new ChatAttachments.Attachment("legacy-i", "pic.png", "image/png",
            "image", img.path(), Files.size(img.path()));
        assertNull(legacyImg.fileKey());
        assertTrue(ChatAttachments.imageDataUrl(legacyImg).startsWith("data:image/png;base64,"));
    }

    @Test
    void symlinkRejectedByLoadAndByReadMethods() throws Exception {
        var s = store();
        Path outside = dir.resolve("outside.txt");
        Files.writeString(outside, "must-not-read", StandardCharsets.UTF_8);
        Path link = dir.resolve("link.txt");
        Files.createSymbolicLink(link, outside);

        var symAtt = new ChatAttachments.Attachment("sym", "link.txt", "text/plain",
            "document", link, Files.size(outside));
        assertThrows(IOException.class, () -> ChatAttachments.readAllNoFollow(symAtt),
            "symlink 必须被 NOFOLLOW 拒绝");
        assertThrows(IOException.class, () -> ChatAttachments.imageDataUrl(symAtt),
            "imageDataUrl 对 symlink 必须抛 IOException");
        var placeholder = ChatAttachments.extractText(symAtt, 100);
        assertTrue(placeholder.contains("读取失败"), "extractText 失败应返回占位: " + placeholder);

        // 用户目录内的 symlink：load 也必须跳过（返回 null）
        Path userDir = dir.resolve("sessions/attachments/userA");
        Files.createDirectories(userDir);
        Path dirLink = userDir.resolve("link0000001-evil.txt");
        Files.createSymbolicLink(dirLink, outside);
        assertNull(s.load("userA", "link0000001"), "load 不得跟随 symlink");

        // 已 load 的附件被替换为 symlink：读取也必须拒绝
        var saved = s.save("userA", "real.txt", "text/plain", b64("real"));
        var loaded = s.load("userA", saved.id());
        assertNotNull(loaded);
        Files.delete(loaded.path());
        Files.createSymbolicLink(loaded.path(), outside);
        assertThrows(IOException.class, () -> ChatAttachments.readAllNoFollow(loaded));
        assertTrue(ChatAttachments.extractText(loaded, 100).contains("读取失败"));
        assertThrows(IOException.class, () -> ChatAttachments.imageDataUrl(loaded));
    }

    @Test
    void replacementAfterLoadRejectedForDifferentSizeAndSameSize() throws Exception {
        var s = store();
        // 不同大小替换
        var saved = s.save("userA", "note.txt", "text/plain", b64("original-content"));
        var loaded = s.load("userA", saved.id());
        assertNotNull(loaded);
        Object oldKey = loaded.fileKey();
        assertNotNull(oldKey);
        assertTrue(ChatAttachments.extractText(loaded, 1000).contains("original-content"));

        Path diffTmp = loaded.path().resolveSibling("replacement-diff.tmp");
        Files.writeString(diffTmp, "evil", StandardCharsets.UTF_8);
        Files.move(diffTmp, loaded.path(), StandardCopyOption.REPLACE_EXISTING);
        Object newKey = Files.readAttributes(loaded.path(), BasicFileAttributes.class,
            java.nio.file.LinkOption.NOFOLLOW_LINKS).fileKey();
        assertNotEquals(oldKey, newKey, "替换文件应产生不同 fileKey");
        assertThrows(IOException.class, () -> ChatAttachments.readAllNoFollow(loaded),
            "load 后同路径被替换必须拒绝");
        var ph = ChatAttachments.extractText(loaded, 1000);
        assertTrue(ph.contains("读取失败"), "替换后 extractText 应返回失败占位: " + ph);
        assertFalse(ph.contains("evil"), "不得读取替换后的新内容");
        assertThrows(IOException.class, () -> ChatAttachments.imageDataUrl(loaded));

        // 同大小不同文件替换
        var sameSaved = s.save("userA", "same.txt", "text/plain", b64("AAAA"));
        var sameLoaded = s.load("userA", sameSaved.id());
        assertNotNull(sameLoaded);
        Object sameOldKey = sameLoaded.fileKey();
        assertNotNull(sameOldKey);
        long size = Files.size(sameLoaded.path());
        Path sameTmp = sameLoaded.path().resolveSibling("replacement-same.tmp");
        Files.writeString(sameTmp, "BBBB", StandardCharsets.UTF_8);
        assertEquals(size, Files.size(sameTmp), "测试需同大小替换");
        Files.move(sameTmp, sameLoaded.path(), StandardCopyOption.REPLACE_EXISTING);
        Object sameNewKey = Files.readAttributes(sameLoaded.path(),
            BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS).fileKey();
        assertNotEquals(sameOldKey, sameNewKey);
        var ex = assertThrows(IOException.class,
            () -> ChatAttachments.readAllNoFollow(sameLoaded),
            "同大小不同文件替换也必须因 fileKey 变化被拒绝");
        assertNotNull(ex.getMessage());
        var phSame = ChatAttachments.extractText(sameLoaded, 1000);
        assertTrue(phSame.contains("读取失败"), phSame);
        assertFalse(phSame.contains("BBBB"), "不得读取同大小替换文件内容");
        assertThrows(IOException.class, () -> ChatAttachments.imageDataUrl(sameLoaded));
    }

    @Test
    void oversizeAndMissingFileRejectedByImageReadAndTextPlaceholder() throws Exception {
        var s = store();
        Path userDir = dir.resolve("sessions/attachments/userA");
        Files.createDirectories(userDir);
        Path big = userDir.resolve("big00000001-big.bin");
        try (var raf = new RandomAccessFile(big.toFile(), "rw")) {
            raf.setLength(ChatAttachments.MAX_ATTACHMENT_BYTES + 1L);
        }
        var bigAtt = s.load("userA", "big00000001");
        assertNotNull(bigAtt, "load 应能取到超限文件元数据");
        assertTrue(bigAtt.size() > ChatAttachments.MAX_ATTACHMENT_BYTES);
        var ex = assertThrows(IOException.class, () -> ChatAttachments.readAllNoFollow(bigAtt),
            "超过 20MB 读取上限必须拒绝");
        assertTrue(ex.getMessage().contains("上限"), ex.getMessage());
        assertThrows(IOException.class, () -> ChatAttachments.imageDataUrl(bigAtt));
        var placeholder = ChatAttachments.extractText(bigAtt, 100);
        assertTrue(placeholder.contains("读取失败"), placeholder);

        // 缺失文件：extractText 占位、imageDataUrl 抛 IOException
        var missing = new ChatAttachments.Attachment("m", "missing.txt", "text/plain",
            "document", dir.resolve("nope.txt"), 10);
        assertTrue(ChatAttachments.extractText(missing, 100).contains("读取失败"));
        assertThrows(IOException.class, () -> ChatAttachments.imageDataUrl(missing));
        assertThrows(IOException.class, () -> ChatAttachments.readAllNoFollow(null));
    }
}
