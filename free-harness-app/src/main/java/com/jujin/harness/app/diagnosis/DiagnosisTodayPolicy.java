package com.jujin.harness.app.diagnosis;

import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import java.util.Map;
import java.util.function.BiPredicate;

/**
 * Batch "already diagnosed today" policy shared by the agent tool and HTTP route.
 *
 * <p>Formal DAG runs count for light/full; quick batches only count today's pm-loop
 * entries. Any invest style counts (a formal diagnosis made with another style is
 * still today's work). Failed runs never count. Mode is canonicalized so
 * quick/pm/pm-loop all share one branch.
 */
public final class DiagnosisTodayPolicy {

    private DiagnosisTodayPolicy() {}

    public static BiPredicate<String, String> todayDoneOf(JsonlDiagnosisStore store) {
        return (code, mode) -> {
            if (store == null) return false;
            try {
                boolean quick = "pm-loop".equals(DiagnosisRunService.canonicalMode(mode));
                String today = TimeUtils.nowCn().toString();
                var scope = quick ? JsonlDiagnosisStore.DiagnosisScope.ALL
                    : JsonlDiagnosisStore.DiagnosisScope.FORMAL;
                for (var row : store.loadRecent(code, Market.CN, null, 10, scope)) {
                    if (!today.equals(String.valueOf(row.get("date")))) continue;
                    if (quick && !"pm-loop".equals(row.get("orchestration"))) continue;
                    if (isFailed(row)) continue;
                    return true;
                }
            } catch (Exception ignored) {
                // 判定失败按"没诊过"——宁可多跑一只，也不吞用户的数据
            }
            return false;
        };
    }

    /** Failed runs stay in the audit ledger but must not satisfy the today-done gate. */
    static boolean isFailed(Map<String, Object> row) {
        if ("failed".equals(String.valueOf(row.get("status")))) return true;
        Object failed = row.get("failedNodes");
        return failed != null && String.valueOf(failed).contains("pm_loop:failed");
    }

    public static String skipScopeOf(String mode) {
        return "pm-loop".equals(DiagnosisRunService.canonicalMode(mode)) ? "quick" : "formal";
    }
}
