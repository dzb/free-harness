package com.jujin.harness.app.goal.validate;

import com.jujin.harness.app.goal.GoalValidation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 预设命令探测 + 退出码/超时/异常/输出截断（fake runner）。 */
class CommandGoalValidatorTest {

    @TempDir
    Path dir;

    private static final class Fake implements CommandRunner {
        List<String> last;
        Result result = new Result(0, false, "ok");
        Exception error;

        @Override public Result run(List<String> command, Path cwd, Path root, Duration timeout)
                throws Exception {
            last = new ArrayList<>(command);
            if (error != null) throw error;
            return result;
        }
    }

    private Path project(String... files) throws Exception {
        for (String f : files) Files.writeString(dir.resolve(f), "", StandardCharsets.UTF_8);
        return dir;
    }

    private String run(GoalValidation.Kind kind, Fake fake) {
        return new CommandGoalValidator(fake).validate(kind, dir, dir, Duration.ofSeconds(30))
            .detail();
    }

    @Test
    void detectsFiveProjectPresets() throws Exception {
        var fake = new Fake();
        for (String f : List.of("jeno.toml", "pom.xml", "build.gradle", "package.json",
            "pyproject.toml")) {
            Files.createDirectories(dir);
            for (var p : Files.list(dir).toList()) Files.deleteIfExists(p);
            project(f);
            run(GoalValidation.Kind.TEST, fake);
            assertTrue(fake.last.size() >= 2, f);
            run(GoalValidation.Kind.BUILD, fake);
            assertTrue(fake.last.size() >= 2, f);
        }
    }

    @Test
    void buildsExactCommands() throws Exception {
        var fake = new Fake();
        project("jeno.toml");
        run(GoalValidation.Kind.TEST, fake);
        assertEquals(List.of("jeno", "test"), fake.last);
        run(GoalValidation.Kind.BUILD, fake);
        assertEquals(List.of("jeno", "build"), fake.last);

        Files.delete(dir.resolve("jeno.toml"));
        project("pom.xml");
        run(GoalValidation.Kind.TEST, fake);
        assertEquals(List.of("mvn", "test"), fake.last);
        run(GoalValidation.Kind.BUILD, fake);
        assertEquals(List.of("mvn", "-q", "-DskipTests", "compile"), fake.last);

        Files.delete(dir.resolve("pom.xml"));
        project("build.gradle.kts");
        run(GoalValidation.Kind.TEST, fake);
        assertEquals(List.of("gradle", "test"), fake.last);
        run(GoalValidation.Kind.BUILD, fake);
        assertEquals(List.of("gradle", "compileJava"), fake.last);

        Files.delete(dir.resolve("build.gradle.kts"));
        project("package.json");
        run(GoalValidation.Kind.TEST, fake);
        assertEquals(List.of("npm", "test"), fake.last);
        run(GoalValidation.Kind.BUILD, fake);
        assertEquals(List.of("npm", "run", "build"), fake.last);

        Files.delete(dir.resolve("package.json"));
        project("setup.py");
        run(GoalValidation.Kind.TEST, fake);
        assertEquals(List.of("python3", "-m", "pytest"), fake.last);
        run(GoalValidation.Kind.BUILD, fake);
        assertEquals(List.of("python3", "-m", "compileall", "-q", "."), fake.last);
    }

    @Test
    void unknownProjectFailsClosed() {
        var fake = new Fake();
        var r = new CommandGoalValidator(fake).validate(GoalValidation.Kind.TEST,
            dir, dir, Duration.ofSeconds(30));
        assertFalse(r.passed());
        assertTrue(r.detail().contains("无法判定验证命令"), r.detail());
        assertEquals(null, fake.last, "未知项目不得执行任何命令");
    }

    @Test
    void exitCodeTimeoutAndExceptionMapToFailure() throws Exception {
        var fake = new Fake();
        project("jeno.toml");
        fake.result = new CommandRunner.Result(2, false, "tests failed");
        assertFalse(new CommandGoalValidator(fake).validate(GoalValidation.Kind.TEST,
            dir, dir, Duration.ofSeconds(30)).passed());

        fake.result = new CommandRunner.Result(-1, true, "partial");
        var timed = new CommandGoalValidator(fake).validate(GoalValidation.Kind.TEST,
            dir, dir, Duration.ofSeconds(30));
        assertFalse(timed.passed());
        assertTrue(timed.timedOut());
        assertTrue(timed.detail().contains("验证超时"), timed.detail());

        fake.error = new java.io.IOException("no exec");
        var failed = new CommandGoalValidator(fake).validate(GoalValidation.Kind.TEST,
            dir, dir, Duration.ofSeconds(30));
        assertFalse(failed.passed());
        assertTrue(failed.detail().contains("启动失败"), failed.detail());
    }

    @Test
    void detailIsTruncatedToTail() throws Exception {
        var fake = new Fake();
        project("jeno.toml");
        fake.result = new CommandRunner.Result(1, false, "x".repeat(2000));
        var detail = run(GoalValidation.Kind.TEST, fake);
        assertTrue(detail.length() <= 500, "detail 必须截到 500 字符: " + detail.length());
        assertTrue(detail.endsWith("x"));
    }
}
