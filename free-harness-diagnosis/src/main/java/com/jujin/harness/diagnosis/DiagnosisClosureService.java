package com.jujin.harness.diagnosis;

import com.jujin.harness.market.service.AlertService;
import com.jujin.harness.market.store.InvalidationLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 诊断后置闭环 — PM 出决策后立刻做两件事（路线 B 阶段 3）：
 *
 * <ol>
 *   <li><b>验证单</b>：把失效条件落成 {@link InvalidationLedger} 票据（含复核到期日）</li>
 *   <li><b>自动预警</b>：失效条件里能抽出价格阈值的（"跌破 1338 元"），
 *       直接建 {@link AlertService} 价格预警——到价即可观测，无需人盯盘</li>
 * </ol>
 *
 * <p>刻意 fail-soft：闭环失败绝不能影响诊断结果本身（诊断已经跑完并缓存了）。
 */
public final class DiagnosisClosureService {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisClosureService.class);

    /** 复核窗口（自然日）— 价量类判断一个月内足够证伪。 */
    static final int HORIZON_DAYS = 30;

    private final InvalidationLedger tracker;
    private final AlertService alerts;

    @com.jujin.freeway.ioc.annotation.Inject
    public DiagnosisClosureService(InvalidationLedger tracker, AlertService alerts) {
        this.tracker = tracker;
        this.alerts = alerts;
    }

    /**
     * 诊断收尾：建验证单 + （价格型）自动预警。
     *
     * @return 建成的验证单（invalidation 空白时为 empty——不可证伪的判断不入账）
     */
    public InvalidationLedger.Ticket closeOut(String code, String name, String investStyle,
                                               String decision, int confidence,
                                               String invalidation) {
        return closeOut(code, name, investStyle, decision, confidence, invalidation, null);
    }

    /** 带账户的收尾 — 自动预警必须落回发起诊断的账户，不能写默认账户。 */
    public InvalidationLedger.Ticket closeOut(String code, String name, String investStyle,
                                               String decision, int confidence,
                                               String invalidation, String accountId) {
        try {
            var ticket = tracker.record(code, name, investStyle, decision, confidence,
                invalidation, HORIZON_DAYS).orElse(null);
            if (ticket == null) {
                LOG.info("诊断闭环 {}: 无失效条件（不可证伪），不建验证单", code);
                return null;
            }
            if ("price".equals(ticket.conditionType()) && alerts != null) {
                // 预警方向语义：失效条件"跌破 X" → 股价低于 X 时提醒（below）
                alerts.add(accountId != null && !accountId.isBlank()
                        ? accountId : com.jujin.harness.market.store.AccountStore.DEFAULT_ID,
                    code, name != null ? name : code, ticket.priceLevel(),
                    ticket.direction() != null ? ticket.direction() : "below");
                LOG.info("诊断闭环 {}: 验证单 #{} + 价格预警 {} {}", code, ticket.id(),
                    ticket.direction(), ticket.priceLevel());
            } else {
                LOG.info("诊断闭环 {}: 验证单 #{}（语义型，待人工/agent 复核，到期 {}）",
                    code, ticket.id(), ticket.dueDate());
            }
            return ticket;
        } catch (Exception e) {
            // fail-soft：闭环失败不影响已完成的诊断
            LOG.warn("诊断闭环失败 {}: {}", code, e.getMessage());
            return null;
        }
    }
}
