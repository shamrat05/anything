package dev.fastsearch.core;

/** Fixed-size, in-memory-only sequence of optional signed battery current samples. */
public final class BatteryTrend {
    public static final int LIMIT = 30;
    private final double[] values = new double[LIMIT];
    private int next, count;

    public void add(Double current) {
        values[next] = current == null || !Double.isFinite(current) ? Double.NaN : current;
        next = (next + 1) % LIMIT;
        if (count < LIMIT) count++;
    }

    public void clear() {
        java.util.Arrays.fill(values, Double.NaN);
        next = 0;
        count = 0;
    }

    public double[] snapshot() {
        double[] result = new double[count];
        for (int i = 0; i < count; i++) result[i] = values[(next - count + i + LIMIT) % LIMIT];
        return result;
    }

    public static double[] range(double[] samples) {
        double low = Double.POSITIVE_INFINITY, high = Double.NEGATIVE_INFINITY;
        for (double value : samples) {
            if (!Double.isFinite(value)) continue;
            low = Math.min(low, value);
            high = Math.max(high, value);
        }
        return low == Double.POSITIVE_INFINITY ? null : new double[]{low, high};
    }
}
