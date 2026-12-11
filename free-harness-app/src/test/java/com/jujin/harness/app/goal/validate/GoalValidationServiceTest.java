package com.jujin.harness.app.goal.validate;

import com.jujin.harness.app.goal.GoalStatus;
import com.jujin.harness.app.goal.GoalStore;
import com.jujin.harness.app.goal.GoalValidation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 验证服务：双层开关、cwd 逃逸、单飞、结果记录。 */
class GoalValidationServiceTest {

    @TempDir
    Path dir;

    private static GoalValidator passing(AtomicInteger calls) {
        return (kind, cwd, root, timeout) -> {
            calls.incrementAndGet();
            return new GoalValidator.Result(true, false, "ok", 5);
        };
    }

    private GoalStore storeWithGoal() {
        var store = new GoalStore();
        store.create("s1", "目标", "");
        return store;
    }

    private GoalStore enabled(GoalStore store) {
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        return store;
    }

    @Test
    void globalOffSkipsWithoutRunning() {
        var calls = new AtomicInteger();
        var store = enabled(storeWithGoal());
        var service = new GoalValidationService(store, passing(calls), false,
            dir.toString(), 1);

        var outcome = service.verify("s1", store.get("s1"));

        assertFalse(outcome.run());
        assertTrue(outcome.ok());
        assertEquals(0, calls.get());
    }

    @Test
    void targetOffSkipsWithoutRunning() {
        var calls = new AtomicInteger();
        var store = storeWithGoal();
        var service = new GoalValidationService(store, passing(calls), true,
            dir.toString(), 1);

        var outcome = service.verify("s1", store.get("s1"));

        assertFalse(outcome.run());
        assertEquals(0, calls.get());
    }

    @Test
    void passAndFailRecordLastResult() {
        var calls = new AtomicInteger();
        var store = enabled(storeWithGoal());
        var service = new GoalValidationService(store, passing(calls), true,
            dir.toString(), 1);

        var pass = service.verify("s1", store.get("s1"));
        assertTrue(pass.ok(), pass.detail());
        var recorded = store.getValidation("s1");
        assertEquals(GoalValidation.STATUS_PASSED, recorded.lastStatus());
        assertTrue(recorded.lastCheckedAt() > 0);

        var failing = new GoalValidationService(store,
            (kind, cwd, root, timeout) -> new GoalValidator.Result(false, false, "boom", 3),
            true, dir.toString(), 1);
        var fail = failing.verify("s1", store.get("s1"));
        assertFalse(fail.ok());
        assertEquals(GoalValidation.STATUS_FAILED, store.getValidation("s1").lastStatus());
        assertTrue(store.getValidation("s1").lastDetail().contains("boom"));
    }

    @Test
    void cwdEscapeFailsClosed() {
        var calls = new AtomicInteger();
        var store = storeWithGoal();
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, "../outside", 30));
        var service = new GoalValidationService(store, passing(calls), true,
            dir.toString(), 1);

        var outcome = service.verify("s1", store.get("s1"));

        assertFalse(outcome.ok());
        assertTrue(outcome.detail().contains("cwd"), outcome.detail());
        assertEquals(0, calls.get());
    }

    @Test
    void absoluteCwdRejected() {
        var calls = new AtomicInteger();
        var store = storeWithGoal();
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, dir.toAbsolutePath().toString(), 30));
        var service = new GoalValidationService(store, passing(calls), true,
            dir.toString(), 1);

        assertFalse(service.verify("s1", store.get("s1")).ok());
        assertEquals(0, calls.get());
    }

    @Test
    void singleFlightPerSession() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var store = enabled(storeWithGoal());
        var service = new GoalValidationService(store,
            (kind, cwd, root, timeout) -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new GoalValidator.Result(true, false, "ok", 5);
            }, true, dir.toString(), 1);

        var first = new java.util.concurrent.atomic.AtomicReference<GoalValidationService.Outcome>();
        var thread = new Thread(() -> first.set(service.verify("s1", store.get("s1"))));
        thread.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        var second = service.verify("s1", store.get("s1"));
        assertFalse(second.ok());
        assertTrue(second.detail().contains("仍在运行"), second.detail());

        release.countDown();
        thread.join(5_000);
        assertTrue(first.get().ok());
    }

    @Test
    void timeoutMapsToTimeoutStatus() {
        var store = enabled(storeWithGoal());
        var service = new GoalValidationService(store,
            (kind, cwd, root, timeout) -> new GoalValidator.Result(false, true, "慢", 30_000),
            true, dir.toString(), 1);

        var outcome = service.verify("s1", store.get("s1"));

        assertEquals(GoalValidation.STATUS_TIMEOUT, outcome.status());
        assertEquals(GoalValidation.STATUS_TIMEOUT, store.getValidation("s1").lastStatus());
    }

    @Test
    void nullOrNonPursuingGoalIsFailClosed() {
        var calls = new AtomicInteger();
        var store = enabled(storeWithGoal());
        var service = new GoalValidationService(store, passing(calls), true,
            dir.toString(), 1);

        var missing = service.verify("s1", null);
        assertFalse(missing.ok(), "目标不存在按失败处理");

        var paused = store.update("s1", new GoalStore.Patch(GoalStatus.PAUSED, null, null, null,
            "暂停")).goal();
        var skipped = service.verify("s1", paused);
        assertFalse(skipped.run(), "非 pursuing 不跑验证");
        assertEquals(0, calls.get());
    }

    @Test
    void nullValidatorResultIsUndecidableFailure() {
        var store = enabled(storeWithGoal());
        var service = new GoalValidationService(store,
            (kind, cwd, root, timeout) -> null, true, dir.toString(), 1);

        var outcome = service.verify("s1", store.get("s1"));

        assertFalse(outcome.ok());
        assertTrue(outcome.detail().contains("不可判定"), outcome.detail());
        assertEquals(GoalValidation.STATUS_FAILED, store.getValidation("s1").lastStatus());
    }
}
