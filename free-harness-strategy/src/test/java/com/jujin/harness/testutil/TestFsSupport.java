package com.jujin.harness.testutil;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;

/** 测试文件系统能力辅助：POSIX 权限断言与跨平台写失败注入（不依赖 chmod）。 */
public final class TestFsSupport {

    private TestFsSupport() {}

    public static boolean posixSupported() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    public static boolean dosReadOnlySupported() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("dos");
    }

    /**
     * 在 AtomicWrite 的临时文件路径放置非空目录，使 deleteIfExists/写入稳定失败（POSIX/Windows 通用）。
     * 返回阻塞目录路径，调用方用 {@link #unblockAtomicWriteTmp(Path)} 恢复。
     */
    public static Path blockAtomicWriteTmp(Path target) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Path blocker = tmp.resolve("blocker");
        Files.createDirectories(blocker.getParent());
        Files.writeString(blocker, "block");
        return tmp;
    }

    public static void unblockAtomicWriteTmp(Path tmp) throws IOException {
        if (tmp == null) return;
        Files.deleteIfExists(tmp.resolve("blocker"));
        Files.deleteIfExists(tmp);
    }
}
