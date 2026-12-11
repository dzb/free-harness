package com.jujin.harness.app.goal.validate;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** 命令执行器 SPI（无 shell；测试可注入 fake）。 */
public interface CommandRunner {

    /** 执行结果：exitCode=-1 表示未能拿到退出码（超时/启动失败看 timedOut/error）。 */
    record Result(int exitCode, boolean timedOut, String output) {}

    Result run(List<String> command, Path cwd, Path root, Duration timeout) throws Exception;
}
