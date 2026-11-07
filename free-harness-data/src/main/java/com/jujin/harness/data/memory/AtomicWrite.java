package com.jujin.harness.data.memory;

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

    /** 原子写字符串到文件（tmp + ATOMIC_MOVE）。 */
    public static void write(Path target, String content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
