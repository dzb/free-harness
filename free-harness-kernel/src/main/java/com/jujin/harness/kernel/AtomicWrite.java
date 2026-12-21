package com.jujin.harness.kernel;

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


    /** 原子写字符串到文件（tmp + ATOMIC_MOVE）。 */
    public static void write(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        moveInto(tmp, target);
    }

    /**
     * 私密原子写：临时文件先收紧到 0600（POSIX），再写入并 rename，避免宽权限窗口。
     */
    public static void writePrivate(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        // 防预置 tmp symlink 指向外部：先删链接，再 NOFOLLOW + CREATE_NEW。
        Files.deleteIfExists(tmp);
        try (var ch = openTmpWithRetry(tmp)) {
            try {
                Files.setPosixFilePermissions(tmp, java.util.Set.of(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // 非 POSIX：保持默认
            }
            ch.write(StandardCharsets.UTF_8.encode(content));
            ch.force(true);
        }
        moveInto(tmp, target);
    }

    private static java.nio.channels.FileChannel openTmpWithRetry(Path tmp) throws IOException {
        try {
            return openPrivateTmp(tmp);
        } catch (java.nio.file.FileAlreadyExistsException race) {
            Files.deleteIfExists(tmp);   // 竞态重建的链接/文件：再删一次
            return openPrivateTmp(tmp);
        }
    }

    private static java.nio.channels.FileChannel openPrivateTmp(Path tmp) throws IOException {
        return java.nio.channels.FileChannel.open(tmp,
            java.nio.file.StandardOpenOption.WRITE,
            java.nio.file.StandardOpenOption.CREATE_NEW,
            java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    /** 原子写字节到文件（tmp + ATOMIC_MOVE；附件等二进制内容）。 */
    public static void writeBytes(Path target, byte[] content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, content);
        moveInto(tmp, target);
    }

    private static void moveInto(Path tmp, Path target) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 6; attempt++) {
            try {
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (java.nio.file.AccessDeniedException e) {
                // Windows: 杀软/索引器短暂持有新文件句柄时，ATOMIC_MOVE+REPLACE 可能瞬时
                // AccessDeniedException；短指数退避重试，仍失败则上抛给调用方 fail-closed。
                last = e;
                try {
                    Thread.sleep(10L * (attempt + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last;
    }
}
