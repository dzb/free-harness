package com.jujin.harness.kernel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 目录布局一次性收编（HOME / APP_DIR / DATA_DIR 模型），幂等，启动时在
 * {@code DataLayout} 目录初始化之前调用（{@code AgentApp.start} → {@link #run()}）。
 *
 * <p>处理三种旧布局：
 * <ol>
 *   <li><b>旧 {@code HARNESS_DATA_DIR} 语义（旧「用户根」）</b>：目录里没有 {@code market.db}，
 *       却有 {@code data/market.db} 或 {@code accounts/} 等用户级项——把它拆开：
 *       行情数据（{@code data/*}）上移一层成为 DATA_DIR 本体；其余用户级项搬到 HOME。</li>
 *   <li><b>旧 XDG 布局</b>（{@code ~/.local/share/free-harness} 等）：仅当 HOME 不存在或为空时，
 *       把 XDG 数据根搬到 HOME，并收编 {@code ~/.config/free-harness} 的配置与
 *       {@code ~/.local/state/free-harness/logs} 的日志。HOME 已有数据时不迁（打印提示）。</li>
 *   <li><b>旧 HOME 数据池</b>（{@code <HOME>/data/market.db}，legacy / 旧开发态默认池）：
 *       DATA_DIR 尚无 {@code market.db} 时，把旧池内容搬到 DATA_DIR（默认 {@code <APP_DIR>/data}）。</li>
 * </ol>
 *
 * <p>所有搬运都不覆盖已存在的目标（冲突时跳过并打印），避免误伤任何一份数据。
 */
public final class LayoutMigration {

    private LayoutMigration() {}

    /** 行情数据（DATA_DIR 本体）的顶层条目名：拆分旧「用户根」时保留在 DATA_DIR，不搬去 HOME。 */
    private static final Set<String> DATA_LEVEL_ENTRIES = Set.of(
        "market.db", "market.db-wal", "market.db-shm",
        "experiments.db", "experiments.db-wal", "experiments.db-shm",
        "memory", "cache", "analytics",
        "documents.db", "documents.db-wal", "documents.db-shm");

    /** 旧「用户根」形状的判据目录名（accounts / sessions / … 任一存在）。 */
    private static final String[] USER_LEVEL_MARKERS = {
        "accounts", "sessions", "diagnosis", "runtime", "profiles", "outputs", "notes", "thesis"
    };

    /**
     * 一次性布局收编总入口（幂等）：由 {@code AgentApp.start} 在 initDataDirs 之前调用。
     */
    public static void run() {
        Path home = DataLayout.homeDir();
        Path data = DataLayout.dataDir();
        if (DataLayout.dataDirExplicit()) {
            splitLegacyDataRoot(data, home);
        }
        // harness.home is a test/embedded sandbox override. In that mode the
        // sandbox HOME is unrelated to the real user.home, so DO NOT inspect the
        // real XDG directories: an app test with an empty sandbox HOME would
        // otherwise "migrate" the developer's real ~/.local/share/free-harness
        // into @TempDir and delete it afterwards.
        String sandboxHome = System.getProperty("harness.home");
        if (sandboxHome == null || sandboxHome.isBlank()) {
            migrateXdgToHome(home, System.getProperty("user.home"),
                System.getenv("XDG_DATA_HOME"), System.getenv("XDG_CONFIG_HOME"),
                System.getenv("XDG_STATE_HOME"));
        }
        adoptLegacyHomePool(home, data);
    }

    // ═══════ ① 旧 HARNESS_DATA_DIR 语义（旧用户根）拆分 ═══════

    /**
     * 若 {@code dataDir} 是旧语义的「用户根」（有 {@code data/*} 或用户级目录/配置），
     * 拆成 DATA_DIR（行情数据上移一层） + HOME（用户级项）。返回是否发生移动。
     *
     * <p>{@code market.db} 已存在不代表一定迁完：上一次可能只搬完 market.db
     * 后就失败/中断。此时旧的用户级目录或 {@code data/} 残项仍在，仍必须继续收编。
     */
    static boolean splitLegacyDataRoot(Path dataDir, Path home) {
        if (dataDir == null || home == null) return false;
        if (!Files.isDirectory(dataDir)) return false;
        if (sameDir(dataDir, home)) return false;
        if (!looksLikeLegacyUserRoot(dataDir)) return false;

        boolean moved = false;
        // ① <dataDir>/data/* 上移一层：行情数据成为 DATA_DIR 本体
        Set<String> fromInner = new LinkedHashSet<>();
        Path inner = dataDir.resolve("data");
        if (Files.isDirectory(inner)) {
            List<Path> children = listQuietly(inner);
            for (Path child : children) {
                String name = child.getFileName().toString();
                fromInner.add(name);
                if (moveEntry(child, dataDir.resolve(name))) moved = true;
            }
            deleteIfEmpty(inner);
        }
        // ② 其余顶层项（用户级：accounts/ sessions/ config.json …）→ HOME
        for (Path child : listQuietly(dataDir)) {
            String name = child.getFileName().toString();
            if (name.equals("data")) continue;
            if (fromInner.contains(name) || DATA_LEVEL_ENTRIES.contains(name)) continue;
            if (moveEntry(child, home.resolve(name))) moved = true;
        }
        if (moved) {
            System.out.println("[layout] 旧 HARNESS_DATA_DIR 用户根已拆分：用户级 → " + home
                + "，行情数据 → " + dataDir);
        }
        return moved;
    }

    /** 旧「用户根」形状：有 data/* 残项、用户级目录或配置（即使 market.db 已搬到顶层）。 */
    static boolean looksLikeLegacyUserRoot(Path dir) {
        Path inner = dir.resolve("data");
        if (Files.isDirectory(inner) && !listQuietly(inner).isEmpty()) return true;
        for (String d : USER_LEVEL_MARKERS) {
            if (Files.isDirectory(dir.resolve(d))) return true;
        }
        return Files.isRegularFile(dir.resolve("config.json"))
            || Files.isRegularFile(dir.resolve("config.toml"));
    }

    // ═══════ ② 旧 XDG 布局 → HOME ═══════

    /**
     * 旧 XDG 布局收编：仅当 HOME 不存在/为空时，把 XDG 数据根搬到 HOME，
     * 并把 {@code ~/.config/free-harness} 的配置与 {@code ~/.local/state/free-harness/logs} 的日志搬入。
     * 返回是否发生移动。
     */
    static boolean migrateXdgToHome(Path home, String userHome, String xdgDataHome,
                                    String xdgConfigHome, String xdgStateHome) {
        if (home == null || userHome == null || userHome.isBlank()) return false;
        Path base = Path.of(userHome);
        Path xdgDataRoot = xdgBase(xdgDataHome, base.resolve(".local/share")).resolve("free-harness");
        if (!Files.isDirectory(xdgDataRoot)) return false;
        if (sameDir(xdgDataRoot, home)) return false;
        if (Files.isDirectory(home) && !isEmptyDir(home)) {
            System.out.println("[layout] 检测到旧 XDG 数据目录 " + xdgDataRoot
                + "，但 " + home + " 已有数据 — 不自动迁移");
            return false;
        }
        boolean moved = false;
        if (Files.isDirectory(home)) deleteIfEmpty(home);
        if (moveEntry(xdgDataRoot, home)) moved = true;
        if (Files.isDirectory(home)) {
            // 配置：~/.config/free-harness/{config.toml,config.json,mcp.json} → HOME
            Path xdgConfigRoot = xdgBase(xdgConfigHome, base.resolve(".config")).resolve("free-harness");
            for (String name : new String[]{"config.toml", "config.json", "mcp.json"}) {
                Path src = xdgConfigRoot.resolve(name);
                if (Files.isRegularFile(src) && !Files.exists(home.resolve(name))) {
                    if (moveEntry(src, home.resolve(name))) moved = true;
                }
            }
            // 日志：~/.local/state/free-harness/logs → HOME/logs
            Path xdgLogs = xdgBase(xdgStateHome, base.resolve(".local/state"))
                .resolve("free-harness").resolve("logs");
            if (Files.isDirectory(xdgLogs)) {
                Path dstLogs = home.resolve("logs");
                if (!Files.exists(dstLogs)) {
                    if (moveEntry(xdgLogs, dstLogs)) moved = true;
                } else {
                    moved |= moveChildren(xdgLogs, dstLogs);
                    deleteIfEmpty(xdgLogs);
                }
            }
        }
        if (moved) System.out.println("[layout] 已收编旧 XDG 布局：" + xdgDataRoot + " → " + home);
        return moved;
    }

    // ═══════ ③ 旧 HOME 数据池 → DATA_DIR ═══════

    /**
     * 旧 HOME 池（{@code <HOME>/data/market.db}）→ DATA_DIR。首次迁移要求旧池有 market.db；
     * 若上次已把 market.db 搬走但其他项失败/中断，仍继续搬残余，不因 DATA_DIR 已有
     * market.db 就永久跳过。返回是否发生移动。
     */
    static boolean adoptLegacyHomePool(Path home, Path dataDir) {
        if (home == null || dataDir == null) return false;
        Path pool = home.resolve("data");
        if (sameDir(pool, dataDir)) return false;
        if (!Files.isDirectory(pool)) return false;
        if (!Files.isRegularFile(pool.resolve("market.db"))
                && !Files.isRegularFile(dataDir.resolve("market.db"))) return false;
        boolean moved = moveChildren(pool, dataDir);
        deleteIfEmpty(pool);
        if (moved) {
            System.out.println("[layout] 旧 HOME 数据池已迁移：" + pool + " → " + dataDir);
        } else if (Files.isDirectory(pool)) {
            System.out.println("[layout] 旧 HOME 数据池迁移未完成：" + pool
                + "（可设 HARNESS_DATA_DIR=" + pool + " 继续使用）");
        }
        return moved;
    }

    // ═══════ 搬运工具（不覆盖已存在目标） ═══════

    /** 把 fromDir 的直接子项搬到 toDir（逐个 {@link #moveEntry}）。 */
    static boolean moveChildren(Path fromDir, Path toDir) {
        boolean moved = false;
        for (Path child : listQuietly(fromDir)) {
            moved |= moveEntry(child, toDir.resolve(child.getFileName().toString()));
        }
        return moved;
    }

    /**
     * 搬运单个条目（文件或目录）；目标已存在则跳过（不覆盖）。
     * 先尝试 rename；跨盘/跨文件系统失败时「复制到同级临时名 → 原子改名 → 删除源」。
     */
    static boolean moveEntry(Path from, Path to) {
        if (!Files.exists(from)) return false;
        if (Files.exists(to)) {
            System.out.println("[layout] 迁移跳过（目标已存在）: " + from + " → " + to);
            return false;
        }
        try {
            Path parent = to.toAbsolutePath().normalize().getParent();
            if (parent != null) Files.createDirectories(parent);
            try {
                Files.move(from, to);
                return true;
            } catch (IOException renameFailed) {
                // 跨盘（Windows 换盘符 / Unix 不同挂载点）：复制 → 改名 → 删源
                Path tmp = to.resolveSibling(to.getFileName() + ".migrating-tmp");
                deleteTree(tmp);
                copyTree(from, tmp);
                Files.move(tmp, to);
                deleteTree(from);
                return true;
            }
        } catch (IOException e) {
            System.out.println("[layout] 迁移失败 " + from + " → " + to + ": " + e.getMessage());
            return false;
        }
    }

    private static void copyTree(Path src, Path dst) throws IOException {
        if (Files.isDirectory(src)) {
            Files.createDirectories(dst);
            try (var s = Files.list(src)) {
                for (Path child : s.toList()) {
                    copyTree(child, dst.resolve(child.getFileName().toString()));
                }
            }
        } else {
            Files.copy(src, dst, StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) return;
        if (Files.isDirectory(p)) {
            try (var s = Files.list(p)) {
                for (Path child : s.toList()) deleteTree(child);
            }
        }
        Files.deleteIfExists(p);
    }

    private static boolean deleteIfEmpty(Path dir) {
        try {
            if (!Files.isDirectory(dir)) return false;
            try (var s = Files.list(dir)) {
                if (s.findAny().isPresent()) return false;
            }
            Files.deleteIfExists(dir);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isEmptyDir(Path dir) {
        try (var s = Files.list(dir)) {
            return s.findAny().isEmpty();
        } catch (IOException e) {
            return false;
        }
    }

    private static List<Path> listQuietly(Path dir) {
        try (var s = Files.list(dir)) {
            return new ArrayList<>(s.toList());
        } catch (IOException e) {
            return List.of();
        }
    }

    private static Path xdgBase(String xdgEnv, Path fallback) {
        return xdgEnv != null && !xdgEnv.isBlank() ? Path.of(xdgEnv) : fallback;
    }

    private static boolean sameDir(Path a, Path b) {
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }
}
