package lab;

import java.util.Arrays;

/** Thread-safe store of timed measurements in milliseconds. Percentiles are exact, not approximated. */
public final class Samples {
    public record Summary(int count, double p50, double p99, double max) {}

    private long[] at = new long[1024];
    private double[] values = new double[1024];
    private int size;

    public synchronized void add(double millis) {
        if (size == values.length) {
            at = Arrays.copyOf(at, size * 2);
            values = Arrays.copyOf(values, size * 2);
        }
        at[size] = System.nanoTime();
        values[size++] = millis;
    }

    public synchronized Summary summary() {
        return summarize(Arrays.copyOf(values, size));
    }

    /** Summary of only the samples added in the last windowMillis. */
    public synchronized Summary recent(long windowMillis) {
        long cutoff = System.nanoTime() - windowMillis * 1_000_000;
        int from = size;
        while (from > 0 && at[from - 1] - cutoff >= 0) from--;
        return summarize(Arrays.copyOfRange(values, from, size));
    }

    /** Summary of the queries that were due between two System.nanoTime() values, whenever they finished. */
    public synchronized Summary between(long fromNanos, long toNanos) {
        return summarize(java.util.stream.IntStream.range(0, size)
                .filter(i -> dueNanos(i) - fromNanos >= 0 && dueNanos(i) - toNanos < 0).mapToDouble(i -> values[i]).toArray());
    }

    private long dueNanos(int i) { return at[i] - (long) (values[i] * 1e6); }

    /** Adds every sample of another store, keeping its times. */
    public void addAll(Samples other) {
        long[] otherAt;
        double[] otherValues;
        synchronized (other) {
            otherAt = Arrays.copyOf(other.at, other.size);
            otherValues = Arrays.copyOf(other.values, other.size);
        }
        synchronized (this) {
            at = Arrays.copyOf(at, Math.max(at.length, size + otherAt.length));
            values = Arrays.copyOf(values, at.length);
            System.arraycopy(otherAt, 0, at, size, otherAt.length);
            System.arraycopy(otherValues, 0, values, size, otherValues.length);
            size += otherAt.length;
        }
    }

    private static Summary summarize(double[] v) {
        if (v.length == 0) return new Summary(0, 0, 0, 0);
        Arrays.sort(v);
        return new Summary(v.length, rank(v, 0.50), rank(v, 0.99), v[v.length - 1]);
    }

    /** Nearest-rank percentile. */
    private static double rank(double[] sorted, double q) {
        return sorted[Math.max(0, (int) Math.ceil(q * sorted.length) - 1)];
    }
}
