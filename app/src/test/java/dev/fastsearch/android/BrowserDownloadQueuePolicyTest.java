package dev.fastsearch.android;

import static dev.fastsearch.android.BrowserDownloadQueuePolicy.Stage.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class BrowserDownloadQueuePolicyTest {
    private static int checks;

    public static void main(String[] args) {
        List<BrowserDownloadQueuePolicy.Entry> initial = rows(
                e("wifi", CONDITION_BLOCKED), e("a", READY), e("held", READY, true, false),
                e("b", READY), e("done", TERMINAL), e("c", READY));
        eq(BrowserDownloadQueuePolicy.starts(initial, 1), "a");
        eq(BrowserDownloadQueuePolicy.starts(initial, 2), "a", "b");
        eq(BrowserDownloadQueuePolicy.starts(initial, 3), "a", "b", "c");
        eq(BrowserDownloadQueuePolicy.starts(initial, 0), "a");
        eq(BrowserDownloadQueuePolicy.starts(initial, 4), "a");
        check(BrowserDownloadQueuePolicy.activeLimit(Integer.MIN_VALUE) == 1);
        check(BrowserDownloadQueuePolicy.activeLimit(Integer.MAX_VALUE) == 1);
        eq(BrowserDownloadQueuePolicy.starts(Collections.emptyList(), 3));
        eq(BrowserDownloadQueuePolicy.starts(rows(e("none", READY, true, false)), 3));

        List<BrowserDownloadQueuePolicy.Entry> loaded = rows(
                e("saving", SAVING), e("older", READY), e("running-wifi", RUNNING),
                e("newer", READY), e("pause-unwinding", PAUSING));
        eq(BrowserDownloadQueuePolicy.starts(loaded, 3));
        eq(BrowserDownloadQueuePolicy.starts(loaded, 1));
        eq(BrowserDownloadQueuePolicy.starts(
                rows(e("done", TERMINAL), e("older", READY), e("running-wifi", RUNNING),
                        e("newer", READY), e("pause-unwinding", PAUSING)), 3), "older");

        List<BrowserDownloadQueuePolicy.Entry> mixed = rows(
                e("ready", READY), e("constraint", CONDITION_BLOCKED), e("already-held", READY, true, false),
                e("running", RUNNING, false, true), e("not-pausable", RUNNING), e("pausing", PAUSING, true, false),
                e("saving", SAVING), e("stable-pause", PAUSED), e("review", NEEDS_REVIEW, true, false),
                e("terminal", TERMINAL, true, false));
        BrowserDownloadQueuePolicy.PausePlan plan = BrowserDownloadQueuePolicy.pauseAll(mixed);
        eq(plan.hold, "ready", "constraint", "running", "stable-pause");
        eq(plan.pause, "running");
        eq(BrowserDownloadQueuePolicy.resumeAll(mixed), "already-held");
        eq(BrowserDownloadQueuePolicy.pauseAll(Collections.emptyList()).hold);
        eq(BrowserDownloadQueuePolicy.pauseAll(Collections.emptyList()).pause);
        eq(BrowserDownloadQueuePolicy.resumeAll(Collections.emptyList()));

        List<BrowserDownloadQueuePolicy.Entry> held = rows(
                e("ready", READY, true, false), e("constraint", CONDITION_BLOCKED, true, false),
                e("running", RUNNING, true, true), e("paused", PAUSED, true, false),
                e("review", NEEDS_REVIEW, true, false), e("not-manual", PAUSED));
        eq(BrowserDownloadQueuePolicy.pauseAll(held).pause, "running");
        eq(BrowserDownloadQueuePolicy.resumeAll(held), "ready", "constraint", "paused");
        eq(BrowserDownloadQueuePolicy.starts(held, 3));
        eq(BrowserDownloadQueuePolicy.starts(rows(e("constraint", CONDITION_BLOCKED),
                e("ready", READY), e("paused", PAUSED), e("review", NEEDS_REVIEW)), 3), "ready");

        List<BrowserDownloadQueuePolicy.Entry> capacity = new ArrayList<>();
        for (int i = 0; i < BrowserDownloadQueuePolicy.MAX_LIVE_JOBS - 1; i++) {
            capacity.add(e("job-" + i, CONDITION_BLOCKED, true, false));
        }
        capacity.add(e("history", TERMINAL));
        check(BrowserDownloadQueuePolicy.canAccept(capacity));
        capacity.add(e("last", PAUSED));
        check(!BrowserDownloadQueuePolicy.canAccept(capacity));
        check(BrowserDownloadQueuePolicy.canAccept(Collections.emptyList()));
        expectInvalid(() -> BrowserDownloadQueuePolicy.starts(rows(e("same", READY), e("same", TERMINAL)), 3));
        expectInvalid(() -> BrowserDownloadQueuePolicy.canAccept(rows(e("same", READY), null)));
        expectInvalid(() -> e("", READY));
        expectImmutable(() -> plan.hold.clear());
        expectImmutable(() -> plan.pause.clear());
        expectImmutable(() -> BrowserDownloadQueuePolicy.starts(initial, 1).clear());
        expectImmutable(() -> BrowserDownloadQueuePolicy.resumeAll(held).clear());

        System.out.println("PASS " + checks + " managed download queue policy checks");
    }

    private static List<BrowserDownloadQueuePolicy.Entry> rows(BrowserDownloadQueuePolicy.Entry... entries) {
        return Arrays.asList(entries);
    }

    private static BrowserDownloadQueuePolicy.Entry e(String id, BrowserDownloadQueuePolicy.Stage stage) {
        return e(id, stage, false, false);
    }

    private static BrowserDownloadQueuePolicy.Entry e(String id, BrowserDownloadQueuePolicy.Stage stage,
                                                      boolean manualHold, boolean canPause) {
        return new BrowserDownloadQueuePolicy.Entry(id, stage, manualHold, canPause);
    }

    private static void eq(List<String> actual, String... expected) {
        if (!actual.equals(Arrays.asList(expected))) {
            throw new AssertionError("Expected " + Arrays.toString(expected) + ", got " + actual);
        }
        checks++;
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Queue check " + (checks + 1));
        checks++;
    }

    private static void expectInvalid(Runnable action) {
        expect(IllegalArgumentException.class, action);
    }

    private static void expectImmutable(Runnable action) {
        expect(UnsupportedOperationException.class, action);
    }

    private static void expect(Class<? extends RuntimeException> expected, Runnable action) {
        try {
            action.run();
            throw new AssertionError("Expected " + expected.getSimpleName());
        } catch (RuntimeException failure) {
            if (!expected.isInstance(failure)) throw failure;
            checks++;
        }
    }
}
