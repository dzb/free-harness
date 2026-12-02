package com.jujin.harness.diagnosis.prompt;
import com.jujin.harness.diagnosis.role.RoleCatalog;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RoleSpec 契约 — identity 单源的三条钉子（2026-11-17 治理）：
 * <ol>
 *   <li>每个角色的身份句渲染后恰好含其 identity（唯一来源）；</li>
 *   <li>模板必须含 identity + market 两个占位（防模板写死丢 identity）；</li>
 *   <li>反回归源码扫描：{@code "You are a/an/the"} 与 {@code "你是"} 只允许出现在
 *       RoleSpec 与其测试（工具性调用白名单）——防止身份句重新散落。</li>
 * </ol>
 */
class RoleSpecTest {

    /** 允许出现硬编码身份句的文件（RoleSpec 本身 + 测试）。 */
    private static final List<String> IDENTITY_OWNER_FILES = List.of("RoleSpec.java", "RoleSpecTest.java");

    @Test
    void everyRoleRendersItsOwnIdentityExactlyOnce() {
        for (var r : RoleCatalog.ALL) {
            var spec = RoleSpec.of(r.id());
            assertNotNull(spec, r.id() + " 无 RoleSpec");
            String opening = spec.opening();
            int occurrences = countOccurrences(opening, r.identity());
            assertEquals(1, occurrences,
                r.id() + " 身份句必须恰好含 identity 一次，实际 " + occurrences + "：[" + opening + "]");
            assertTrue(opening.contains("A-shares"), r.id() + " 身份句缺市场标签：" + opening);
        }
    }

    @Test
    void templateCarriesIdentityAndMarketPlaceholders() {
        // 模板若丢掉任一 %s，渲染会抛 MissingFormatArgument（间接钉住）——这里显式断言更早失败
        assertEquals(3, RoleSpec.TEMPLATE.chars().filter(c -> c == '%').count(),
            "模板必须含 3 个占位（冠词/identity/market）：" + RoleSpec.TEMPLATE);
        assertFalse(RoleSpec.openingOf(RoleSpec.ID_DEBATE_BULL, "A-shares").isEmpty());
    }

    @Test
    void specSetMatchesCatalogOneToOne() {
        assertEquals(RoleCatalog.ALL.size(), RoleSpec.all().size(), "spec 与角色目录须一一对应");
        for (var spec : RoleSpec.all()) {
            assertNotNull(RoleCatalog.byId(spec.role().id()), spec.role().id() + " spec 指向未注册角色");
        }
    }

    @Test
    void nonRoleIdentitiesRender() {
        assertTrue(RoleSpec.openingOf(RoleSpec.ID_NEUTRAL_REFEREE, "A-shares")
            .contains("neutral debate referee"));
        assertTrue(RoleSpec.openingOf(RoleSpec.ID_REVIEWER, "A-shares")
            .contains("agent-loop reviewer"));
        // 中文身份句（复盘/心跳/复核）
        assertTrue(RoleSpec.openingZh("投资复盘提炼员").startsWith("你是"));
        assertTrue(RoleSpec.openingZh("投资复盘提炼员").endsWith("。"));
        // 冠词：元音开头用 an
        assertTrue(RoleSpec.openingOf("agent-loop reviewer", "A-shares").startsWith("You are an "));
        assertTrue(RoleSpec.openingOf("bull advocate", "A-shares").startsWith("You are a "));
    }

    @Test
    void noHardcodedIdentityOutsideRoleSpec() throws Exception {
        Path src = sourceRoot();
        assertNotNull(src, "找不到 diagnosis/src/main/java 源码根，反回归扫描不能静默跳过");
        var offenders = new java.util.ArrayList<String>();
        try (var files = Files.walk(src)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                if (IDENTITY_OWNER_FILES.contains(p.getFileName().toString())) continue;
                for (var line : Files.readAllLines(p).stream().map(String::strip).toList()) {
                    if (line.startsWith("*") || line.startsWith("//")) continue;   // 注释豁免
                    boolean hit = line.contains("\"You are a ")
                        || line.contains("\"You are an ")
                        || line.contains("\"You are the ")
                        || line.contains("\"你是")
                        || line.contains("You are %s")
                        || line.contains("You are the %s");
                    if (hit) offenders.add(p.getFileName() + ": " + line);
                }
            }
        }
        assertTrue(offenders.isEmpty(),
            "身份句必须经 RoleSpec 单源（opening/openingOf/openingZh），发现硬编码：\n"
                + String.join("\n", offenders));
    }

    /** 源码根：优先从 target/classes 反推模块根，兼容在仓库根跑 jeno test。 */
    private static Path sourceRoot() throws Exception {
        try {
            var classes = Path.of(RoleSpecTest.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
            var module = classes.getParent() != null ? classes.getParent().getParent() : null;
            if (module != null) {
                var fromClasses = module.resolve("src/main/java");
                if (Files.isDirectory(fromClasses)) return fromClasses;
            }
        } catch (Exception ignored) {
            // 打包运行/无 CodeSource 时走下面的 cwd 候选
        }
        for (Path candidate : List.of(
                Path.of("src/main/java"),
                Path.of("free-harness-diagnosis", "src", "main", "java"),
                Path.of("..", "src", "main", "java"))) {
            if (Files.isDirectory(candidate)) return candidate;
        }
        return null;
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0, from = 0;
        while ((from = haystack.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }
}
