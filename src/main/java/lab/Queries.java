package lab;

import java.util.Map;

/** The two kinds of query customers run. */
public final class Queries {
    public record Query(String sql, Map<String, Object> params) {}

    private static final long SECOND_US = 1_000_000;

    private static final String RAW_CHART = """
            SELECT intDiv(toUnixTimestamp(ts), {step:Int64}) * {step:Int64} AS t, min(value) AS lo, max(value) AS hi
            FROM readings
            WHERE tenant = {tenant:String} AND series = {series:String}
              AND ts >= fromUnixTimestamp64Micro({from:Int64}) AND ts < fromUnixTimestamp64Micro({to:Int64})
            GROUP BY t ORDER BY t FORMAT JSONCompact""";

    private static final String ROLLUP_CHART = """
            SELECT intDiv(toUnixTimestamp(bucket), {step:Int64}) * {step:Int64} AS t, min(min_v) AS lo, max(max_v) AS hi
            FROM readings_1s
            WHERE tenant = {tenant:String} AND series = {series:String}
              AND bucket >= toDateTime(intDiv({from:Int64}, 1000000)) AND bucket < toDateTime(intDiv({to:Int64}, 1000000))
            GROUP BY t ORDER BY t FORMAT JSONCompact""";

    private static final String VIBRATION = """
            SELECT quantiles(0.5, 0.99)(abs(value)) AS q, stddevPop(value) AS sd
            FROM readings
            WHERE tenant = {tenant:String} AND series = {series:String}
              AND ts >= fromUnixTimestamp64Micro({from:Int64}) AND ts < fromUnixTimestamp64Micro({to:Int64})
            FORMAT JSONCompact""";

    private Queries() {}

    /**
     * Lowest and highest value per step, for a chart about `points` wide. The range is widened to whole steps, so the
     * raw and rollup versions return identical rows.
     */
    public static Query chart(boolean rollup, String tenant, String series, long fromUs, long toUs, int points) {
        long step = Math.max(1, ceilDiv(toUs - fromUs, points * SECOND_US));
        long stepUs = step * SECOND_US;
        long from = Math.floorDiv(fromUs, stepUs) * stepUs;
        long to = ceilDiv(toUs, stepUs) * stepUs;
        return new Query(rollup ? ROLLUP_CHART : RAW_CHART,
                Map.of("tenant", tenant, "series", series, "from", from, "to", to, "step", step));
    }

    /** Needs every raw reading: percentiles and deviation cannot be rebuilt from per-second min and max. */
    public static Query vibration(String tenant, String series, long fromUs, long toUs) {
        return new Query(VIBRATION, Map.of("tenant", tenant, "series", series, "from", fromUs, "to", toUs));
    }

    /** Math.ceilDiv needs Java 18. */
    private static long ceilDiv(long x, long y) {
        return -Math.floorDiv(-x, y);
    }
}
