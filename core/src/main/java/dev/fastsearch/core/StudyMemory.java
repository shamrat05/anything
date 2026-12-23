package dev.fastsearch.core;

/**
 * Spaced repetition with FSRS-6, the scheduler Anki uses. Every card has a stability (the days until the chance
 * to remember it falls to 90 %) and a difficulty from 1 to 10.
 */
public final class StudyMemory {
    public static final int NEW = 0, LEARNING = 1, REVIEW = 2, RELEARNING = 3, VERSION = 2, LONGEST = 36500;
    public static final double GOAL = .9;
    private static final long MINUTE = 60_000L, DAY = 86_400_000L;
    private static final long[] STEPS = {MINUTE, 10 * MINUTE}, AGAIN_STEPS = {10 * MINUTE};
    private static final double[] W = {.212, 1.2931, 2.3065, 8.2956, 6.4133, .8334, 3.0194, .001, 1.8722, .1666, .796, 1.4835,
            .0614, .2629, 1.6483, .6014, 1.8729, .5425, .0912, .0658, .1542};
    private static final double DECAY = -W[20], FACTOR = Math.pow(.9, 1 / DECAY) - 1;

    public static final class State {
        public final int phase, step;
        public final double stability, difficulty;
        /** When the card was last answered, or 0. */
        public final long last;
        public State(int phase, int step, double stability, double difficulty, long last) {
            this.phase = phase; this.step = step; this.stability = stability; this.difficulty = difficulty; this.last = last;
        }
        public static State fresh() { return new State(NEW, 0, 0, 0, 0); }
    }
    public static final class Next {
        public final State state;
        /** Whole days until the next review, or 0 while the card is being learned. */
        public final int days;
        public final long delay;
        private Next(State state, int days, long delay) { this.state = state; this.days = days; this.delay = delay; }
        public String interval() {
            if (delay < 60 * MINUTE) return Math.max(1, delay / MINUTE) + "m";
            if (delay < DAY) return delay / (60 * MINUTE) + "h";
            if (days < 31) return days + "d";
            return days < 365 ? tenth(days / 30.44) + "mo" : tenth(days / 365.25) + "y";
        }
        private static String tenth(double value) {
            long tens = Math.round(value * 10);
            return tens >= 100 || tens % 10 == 0 ? Long.toString(Math.round(value)) : tens / 10 + "." + tens % 10;
        }
    }

    /** The chance to still know a card some days after its last answer. */
    public static double recall(double stability, double days) { return Math.pow(1 + FACTOR * Math.max(0, days) / stability, DECAY); }

    /**
     * @param passed calendar days since the last answer; 0 is the same day
     * @param goal the chance to remember that a review should wait for
     * @param seed any number that stays the same for this answer; it spreads cards that were learned together, 0 does not
     */
    public static Next after(State card, StudySchedule.Choice choice, long now, int passed, double goal, long seed) {
        return all(card, now, passed, goal, seed)[choice.ordinal()];
    }
    /** The four answers next to each other; a better answer never comes back sooner. */
    public static Next[] all(State card, long now, int passed, double goal, long seed) {
        goal = Math.max(.7, Math.min(.98, goal));
        StudySchedule.Choice[] choices = StudySchedule.Choice.values();
        Next[] result = new Next[4];
        int before = 0;
        for (int i = 0; i < 4; i++) {
            int grade = i + 1;
            double stability, difficulty;
            if (card.phase == NEW || card.stability <= 0) { stability = W[grade - 1]; difficulty = clamp(first(grade)); }
            else {
                stability = passed < 1 ? today(card.stability, grade) : later(card, recall(card.stability, passed), grade);
                difficulty = harder(card.difficulty, grade);
            }
            stability = Math.max(.001, Math.min(LONGEST, stability));
            long[] steps = card.phase == REVIEW || card.phase == RELEARNING ? AGAIN_STEPS : STEPS;
            int phase = card.phase == REVIEW || card.phase == RELEARNING ? RELEARNING : LEARNING;
            int step = card.phase == NEW || card.phase == REVIEW ? 0 : Math.max(0, Math.min(steps.length - 1, card.step));
            long wait = -1;
            switch (choices[i]) {
                case AGAIN: step = 0; wait = steps[0]; break;
                case HARD: if (card.phase != REVIEW) wait = step == 0 ? steps.length > 1 ? (steps[0] + steps[1]) / 2 : steps[0] * 3 / 2 : steps[step]; break;
                case GOOD: if (card.phase != REVIEW && step + 1 < steps.length) wait = steps[++step]; break;
                default: break;
            }
            if (wait >= 0) { result[i] = new Next(new State(phase, step, stability, difficulty, now), 0, wait); continue; }
            int days = spread(interval(stability, goal), seed);
            days = Math.min(LONGEST, Math.max(days, before + 1));
            before = days;
            result[i] = new Next(new State(REVIEW, 0, stability, difficulty, now), days, days * DAY);
        }
        return result;
    }
    static int interval(double stability, double goal) {
        return (int) Math.max(1, Math.min(LONGEST, Math.round(stability / FACTOR * (Math.pow(goal, 1 / DECAY) - 1))));
    }
    /** Stability and difficulty for a card that has an interval and an ease from before, as Anki estimates them. */
    public static State known(int interval, int ease, long last) {
        double difficulty = ease <= 0 ? 5 : clamp(11 - (ease - 1300) / 1200. * 5 - 1);
        return new State(REVIEW, 0, Math.max(.1, interval), difficulty, last);
    }
    private static int spread(int days, long seed) {
        if (days < 3 || seed == 0) return days;
        double reach = 1 + .15 * (Math.min(days, 7) - 2.5) + (days > 7 ? .1 * (Math.min(days, 20) - 7) : 0) + (days > 20 ? .05 * (days - 20) : 0);
        int low = Math.max(2, (int) Math.round(days - reach)), high = (int) Math.round(days + reach);
        long mixed = seed * 0x9E3779B97F4A7C15L;
        mixed ^= mixed >>> 32;
        return low + (int) Math.floorMod(mixed, (long) (high - low + 1));
    }
    private static double first(int grade) { return W[4] - Math.exp(W[5] * (grade - 1)) + 1; }
    private static double harder(double difficulty, int grade) {
        double moved = difficulty + (10 - difficulty) * -W[6] * (grade - 3) / 9;
        return clamp(W[7] * first(4) + (1 - W[7]) * moved);
    }
    private static double today(double stability, int grade) {
        double change = Math.exp(W[17] * (grade - 3 + W[18])) * Math.pow(stability, -W[19]);
        return stability * (grade >= 3 ? Math.max(1, change) : change);
    }
    private static double later(State card, double recall, int grade) {
        double s = card.stability, d = card.difficulty;
        if (grade == 1) return Math.min(W[11] * Math.pow(d, -W[12]) * (Math.pow(s + 1, W[13]) - 1) * Math.exp(W[14] * (1 - recall)), s / Math.exp(W[17] * W[18]));
        return s * (1 + Math.exp(W[8]) * (11 - d) * Math.pow(s, -W[9]) * (Math.exp(W[10] * (1 - recall)) - 1) * (grade == 2 ? W[15] : 1) * (grade == 4 ? W[16] : 1));
    }
    private static double clamp(double difficulty) { return Math.max(1, Math.min(10, difficulty)); }
    private StudyMemory() {}
}
