package com.jujin.harness.agent.approval;

/**
 * 一张待审批卡片的引擎侧事实 —— 宿主渲染审批界面所需的最小集合。
 *
 * <p>吸收自 solon-ai {@code HitlCard} 的「稳定投影」思想：引擎内部的挂起态
 * （messages/toolTrace 等）会随运行器演进，宿主只关心「这是哪个调用、要干什么、
 * 为什么拦、能不能记」。因此审批接口只暴露这个不可变投影。
 *
 * @param callId    工具调用实例主键（必须原样回传，批内同名工具靠它区分）
 * @param toolName  拟调用的工具名
 * @param argsJson  参数快照 JSON（只读）
 * @param reason    拦截理由（来自用户规则/owner 策略/高风险闸）
 * @param readOnly  工具是否只读
 * @param alwaysAsk 是否硬闸工具（即使审批模式为 AUTO 也必须逐次确认）
 */
public record ApprovalRequest(String callId, String toolName, String argsJson,
                              String reason, boolean readOnly, boolean alwaysAsk) {
}
