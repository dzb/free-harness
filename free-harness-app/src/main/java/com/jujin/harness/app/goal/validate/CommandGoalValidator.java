package com.jujin.harness.app.goal.validate;

import com.jujin.harness.app.goal.GoalValidation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * 预设命令验证器：只按项目文件探测 test/build 命令，不接受任意 shell。
 *
 * <p>未知项目 fail-closed（passed=false，detail 说明缺什么）。
 */
public final class CommandGoalValidator implements GoalValidator {

    static final int MAX_DETAIL = 500;

    private final CommandRunner runner;

    @com.jujin.freeway.ioc.annotation.Inject
    public CommandGoalValidator(CommandRunner runner) {
        this.runner = runner;
    }

    @Override
    public Result validate(GoalValidation.Kind kind, Path cwd, Path root, Duration timeout) {
        long start = System.currentTimeMillis();
        List<String> command;
        try {
            command = detect(kind, cwd);
        } catch (IllegalStateException e) {
            return new Result(false, false, "无法判定验证命令：" + e.getMessage(),
                System.currentTimeMillis() - start);
        }
        CommandRunner.Result r;
        try {
            r = runner.run(command, cwd, root, timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, false, "验证命令被中断",
                System.currentTimeMillis() - start);
        } catch (Exception e) {
            return new Result(false, false, "验证命令启动失败："
                + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()),
                System.currentTimeMillis() - start);
        }
        long duration = System.currentTimeMillis() - start;
        if (r.timedOut()) {
            return new Result(false, true,
                tail("验证超时：" + String.join(" ", command)), duration);
        }
        boolean passed = r.exitCode() == 0;
        String detail = tail((passed ? "验证通过：" : "验证失败（exit " + r.exitCode() + "）：")
            + String.join(" ", command) + (r.output().isBlank() ? "" : "\n" + r.output()));
        return new Result(passed, false, detail, duration);
    }

    /** 按项目文件探测命令；未知项目抛 IllegalStateException。 */
    static List<String> detect(GoalValidation.Kind kind, Path cwd) {
        boolean test = kind == GoalValidation.Kind.TEST;
        if (Files.exists(cwd.resolve("jeno.toml"))) {
            return test ? List.of("jeno", "test") : List.of("jeno", "build");
        }
        if (Files.exists(cwd.resolve("pom.xml"))) {
            return test ? List.of("mvn", "test")
                : List.of("mvn", "-q", "-DskipTests", "compile");
        }
        if (Files.exists(cwd.resolve("build.gradle")) || Files.exists(cwd.resolve("build.gradle.kts"))) {
            return test ? List.of("gradle", "test") : List.of("gradle", "compileJava");
        }
        if (Files.exists(cwd.resolve("package.json"))) {
            return test ? List.of("npm", "test") : List.of("npm", "run", "build");
        }
        if (Files.exists(cwd.resolve("pyproject.toml")) || Files.exists(cwd.resolve("setup.py"))) {
            return test ? List.of("python3", "-m", "pytest")
                : List.of("python3", "-m", "compileall", "-q", ".");
        }
        throw new IllegalStateException("未识别的项目（缺 jeno.toml/pom.xml/gradle/package.json/pyproject.toml）");
    }

    private static String tail(String s) {
        if (s == null) return "";
        return s.length() <= MAX_DETAIL ? s : s.substring(s.length() - MAX_DETAIL);
    }
}
