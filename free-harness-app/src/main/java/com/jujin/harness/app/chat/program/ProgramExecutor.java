package com.jujin.harness.app.chat.program;

/** 程序轮执行器；实现方负责忙态判断、AgentRunner 调用和结果映射。 */
@FunctionalInterface
public interface ProgramExecutor {
    ProgramResult execute(ProgramTask task) throws Exception;
}
