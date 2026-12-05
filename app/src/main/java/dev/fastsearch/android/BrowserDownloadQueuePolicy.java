package dev.fastsearch.android;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Decisions over the service's ordered snapshot. This class neither starts jobs nor stores state. */
final class BrowserDownloadQueuePolicy {
    static final int DEFAULT_ACTIVE_LIMIT = 1;
    static final int MAX_ACTIVE_LIMIT = 3;
    static final int MAX_LIVE_JOBS = 16;

    enum Stage {
        READY, CONDITION_BLOCKED, RUNNING, PAUSING, SAVING, PAUSED, NEEDS_REVIEW, TERMINAL
    }

    /**
     * The service supplies one row per UUID in FIFO order. RUNNING includes a worker
     * waiting on Wi-Fi or power; CONDITION_BLOCKED denotes a job without a worker.
     * manualHold is independent of the stage, so clearing it never clears a constraint.
     */
    static final class Entry {
        final String id;
        final Stage stage;
        final boolean manualHold;
        final boolean canPause;

        Entry(String id, Stage stage, boolean manualHold, boolean canPause) {
            if (id == null || id.isEmpty()) throw new IllegalArgumentException("Missing job ID");
            this.id = id;
            this.stage = Objects.requireNonNull(stage);
            this.manualHold = manualHold;
            this.canPause = canPause;
        }
    }

    static final class PausePlan {
        /** Set holds on all these rows before dispatching any worker pause. */
        final List<String> hold;
        final List<String> pause;

        private PausePlan(List<String> hold, List<String> pause) {
            this.hold = Collections.unmodifiableList(hold);
            this.pause = Collections.unmodifiableList(pause);
        }
    }

    private BrowserDownloadQueuePolicy() {}

    static int activeLimit(int configured) {
        return configured >= DEFAULT_ACTIVE_LIMIT && configured <= MAX_ACTIVE_LIMIT
                ? configured : DEFAULT_ACTIVE_LIMIT;
    }

    static boolean canAccept(List<Entry> ordered) {
        validate(ordered);
        int live = 0;
        for (Entry entry : ordered) if (entry.stage != Stage.TERMINAL) live++;
        return live < MAX_LIVE_JOBS;
    }

    /**
     * Reserve actual worker slots in the service before starting these jobs. Replan
     * after dispatch failure or worker settle; an older result must not be replayed.
     */
    static List<String> starts(List<Entry> ordered, int configuredLimit) {
        validate(ordered);
        int available = activeLimit(configuredLimit);
        for (Entry entry : ordered) {
            switch (entry.stage) {
                case RUNNING:
                case PAUSING:
                case SAVING:
                    available--;
                    break;
                default:
                    break;
            }
        }
        List<String> start = new ArrayList<>();
        for (Entry entry : ordered) {
            if (available <= 0) break;
            if (entry.stage == Stage.READY && !entry.manualHold) {
                start.add(entry.id);
                available--;
            }
        }
        return Collections.unmodifiableList(start);
    }

    static PausePlan pauseAll(List<Entry> ordered) {
        validate(ordered);
        List<String> hold = new ArrayList<>(), pause = new ArrayList<>();
        for (Entry entry : ordered) {
            switch (entry.stage) {
                case READY:
                case CONDITION_BLOCKED:
                case PAUSED:
                    if (!entry.manualHold) hold.add(entry.id);
                    break;
                case RUNNING:
                    if (entry.canPause) {
                        if (!entry.manualHold) hold.add(entry.id);
                        pause.add(entry.id);
                    }
                    break;
                default:
                    break;
            }
        }
        return new PausePlan(hold, pause);
    }

    /**
     * Clear these holds, then schedule against a new snapshot. For a user-paused
     * worker the service should expose READY only once it is eligible again.
     * A pending pause, save, or job needing individual review is never resumed here.
     */
    static List<String> resumeAll(List<Entry> ordered) {
        validate(ordered);
        List<String> release = new ArrayList<>();
        for (Entry entry : ordered) {
            if (!entry.manualHold) continue;
            switch (entry.stage) {
                case READY:
                case CONDITION_BLOCKED:
                case PAUSED:
                    release.add(entry.id);
                    break;
                default:
                    break;
            }
        }
        return Collections.unmodifiableList(release);
    }

    private static void validate(List<Entry> ordered) {
        Set<String> ids = new HashSet<>();
        for (Entry entry : Objects.requireNonNull(ordered)) {
            if (entry == null || !ids.add(entry.id)) {
                throw new IllegalArgumentException("Missing or duplicate queue entry");
            }
        }
    }
}
