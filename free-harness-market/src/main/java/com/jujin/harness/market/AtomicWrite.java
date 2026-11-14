package com.jujin.harness.market;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 原子写工具 — soloncode 纪律：所有状态文件落盘必须 tmp + ATOMIC_MOVE，
 * 防崩溃时写一半留下脏数据。
 */
public final class AtomicWrite {

    private AtomicWrite() {}

    /**
     * 原子写 + fsync（断电也不丢）：临时文件 force 到盘再 rename。
     * 用于「主表/副表必须同时成立」的持久态（诊断记忆、JSONL 缓存桶）。
     */
    public static void writeForce(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (var ch = java.nio.channels.FileChannel.open(tmp,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
            ch.write(StandardCharsets.UTF_8.encode(content));
            ch.force(true);
        }
        moveInto(tmp, target);
    }

    /** 原子写多行（每行后补 \n）。 */
    public static void writeLines(Path target, java.util.List<String> lines) throws IOException {
        write(target, String.join("\n", lines) + "\n");
    }

    /** 原子写字符串到文件（tmp + ATOMIC_MOVE）。 */
    public static void write(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        moveInto(tmp, target);
    }

    /** 原子写字节到文件（tmp + ATOMIC_MOVE；附件等二进制内容）。 */
    public static void writeBytes(Path target, byte[] content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, content);
        moveInto(tmp, target);
    }

    private static void moveInto(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
