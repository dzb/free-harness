package com.jujin.harness.app.chat.program;

/**
 * 程序轮执行器；实现方负责忙态判断、AgentRunner 调用和结果映射。
 *
 * <p>取消契约：用户停止/中断时应返回 {@link ProgramResult#cancelled(String)}；
 * 也可以抛 {@link InterruptedException}，调度器会恢复中断位并停止本批。不要让
 * ChatAgent 的“已停止”普通文本冒充成功结果。
 *
 * <p>等待契约：需要人工审批时返回 {@link ProgramResult#waiting(String)}（不是 SKIPPED）——
 * 上层据此停用任务、等用户处理，而不是按「忙」自动重试。
 */
@FunctionalInterface
public interface ProgramExecutor {
    ProgramResult execute(ProgramTask task) throws Exception;
}
