package com.jujin.harness.app.diagnosis;

/**
 * 后台诊断完成后的会话回写口。实现驻 ChatModule/Provider，通过懒取 ChatAgent 避免
 * DiagnosisModule → ChatAgent → AbilityRegistry → RunDiagnosisAbility 的构造环。
 */
@FunctionalInterface
public interface DiagnosisChatNotifier {

    /** @return true = 已写进发起会话；false = 会话不存在/正忙/写入失败 */
    boolean append(String sessionId, String text);

    /** 无会话回写（单测/旧装配）。 */
    DiagnosisChatNotifier NOOP = (sessionId, text) -> false;
}
