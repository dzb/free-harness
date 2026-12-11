package com.jujin.harness.app.goal.validate;

import com.jujin.harness.app.goal.GoalValidation;
import java.nio.file.Path;
import java.time.Duration;

/** 目标达成验证器 SPI。 */
public interface GoalValidator {

    /** 验证结果；detail 面向用户（命令 + 退出码 + 输出尾部）。 */
    record Result(boolean passed, boolean timedOut, String detail, long durationMs) {}

    Result validate(GoalValidation.Kind kind, Path cwd, Path root, Duration timeout);
}
