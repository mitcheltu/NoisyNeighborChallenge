package lab;

import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * Moves customer N01 from its own database into the central one while it keeps writing and querying.
 *
 * 1. Write every new reading to both databases, starting at a cut-off time.
 * 2. On the separate server, turn everything older than the cut-off into finished central-format files: translated,
 *    sorted, summarized and merged. The central database only attaches them, so its customers are not slowed down.
 * 3. Compare row count and checksum on both sides, in chunks that wait their turn in the central query scheduler.
 * 4. Switch reads. The separate database keeps receiving writes, so switching back stays possible.
 *
 * The bulk method is the obvious alternative: the central database pulls and converts everything in one big query.
 */
public final class Move implements AutoCloseable {
    public enum Route { SEPARATE, BOTH, CENTRAL }

    public record Outcome(long rows, long millis, int chunks) {}

    /** Rows and checksum on each side. */
    public record Check(long separateRows, long centralRows, boolean identical) {}

    private static final String ID = Tenants.NEWCOMER;
    private static final long CHUNK_US = 20 * 60_000_000L;
    private static final Duration LONG = Duration.ofMinutes(5);
    private static final List<String> TABLES = List.of("readings", "readings_1s");
    private static final String TELEMETRY = """
            CREATE TABLE IF NOT EXISTS telemetry
            (
                channel LowCardinality(String),
                at      DateTime64(6, 'UTC') CODEC(DoubleDelta, ZSTD(1)),
                reading Float64 CODEC(ZSTD(1))
            )
            ENGINE = MergeTree PARTITION BY toYYYYMM(at) ORDER BY (channel, at)""";
    private static final String SEPARATE_CHART = """
            SELECT intDiv(toUnixTimestamp(at), {step:Int64}) * {step:Int64} AS t,
                   min(reading) * {factor:Float64} AS lo, max(reading) * {factor:Float64} AS hi
            FROM telemetry
            WHERE channel = {channel:String}
              AND at >= fromUnixTimestamp64Micro({from:Int64}) AND at < fromUnixTimestamp64Micro({to:Int64})
            GROUP BY t ORDER BY t FORMAT JSONCompact""";

    private final ClickHouse separate;
    private final ClickHouse central;
    private final String separateHost;
    private final IngestBuffer separateWrites;
    private final SlotScheduler separateQueries = new SlotScheduler(2, 2, 1_000, Pipeline.MAX_WAIT_MILLIS, false);
    private volatile Route route = Route.SEPARATE;
    private volatile long cutoffUs = Long.MAX_VALUE;

    /** separateHost is the separate server's name as the central server sees it. */
    public Move(ClickHouse separate, ClickHouse central, String separateHost) {
        this.separateHost = separateHost;
        this.separate = separate;
        this.central = central;
        this.separateWrites = new IngestBuffer(tsv -> separate.insertTsv("telemetry", tsv), false, 1, 200_000, 5_000, 200);
    }

    public Route route() { return route; }

    /** Gives N01 six hours of history in its own format, copied from customer C's flight. */
    public static void seed(ClickHouse separate, ClickHouse central, String centralHost) throws Exception {
        separate.query(TELEMETRY, Map.of());
        String source = "readings WHERE tenant = 'c' AND origin = 'seed'";
        long expected = number(central, "SELECT count() FROM " + source);
        if (number(separate, "SELECT count() FROM telemetry WHERE at < '2026-02-01'") == expected) return;
        System.out.println("seeding " + expected + " rows for " + ID + "'s separate database");
        separate.query("TRUNCATE TABLE telemetry", Map.of());
        separate.query("INSERT INTO telemetry SELECT " + ClientFormat.sqlTheirName() + ", ts, " + ClientFormat.sqlTheirValue()
                + " FROM " + remote(centralHost, central, "readings") + " WHERE tenant = 'c' AND origin = 'seed'", Map.of(), LONG);
        separate.query("OPTIMIZE TABLE telemetry FINAL", Map.of(), LONG);
    }

    /** Back to the start: N01 lives only in its own database, holding only its history. No load may be running. */
    public void reset() throws Exception {
        route = Route.SEPARATE;
        cutoffUs = Long.MAX_VALUE;
        separateWrites.drain();
        separateWrites.resetStats();
        separate.query("ALTER TABLE telemetry DROP PARTITION " + YearMonth.now(ZoneOffset.UTC).toString().replace("-", ""), Map.of());
        for (String table : TABLES) {
            for (String origin : new String[]{"moved", "live"}) {
                central.query("ALTER TABLE " + table + " DROP PARTITION '" + origin + "'", Map.of());
            }
        }
    }

    /** False means the sender must retry. The central queue is asked first, so neither side gets a row the other refused. */
    public boolean ingest(Pipeline pipeline, byte[] theirTsv, int rows) {
        long from = cutoffUs;
        if (from != Long.MAX_VALUE) {
            String translated = ClientFormat.toCentral(ID, new String(theirTsv, java.nio.charset.StandardCharsets.UTF_8), from);
            int kept = (int) translated.chars().filter(c -> c == '\n').count();
            if (kept > 0 && !pipeline.ingest(ID, translated.getBytes(java.nio.charset.StandardCharsets.UTF_8), kept)) return false;
        }
        return separateWrites.offer(ID, theirTsv, rows);
    }

    /** Answers in central names and units wherever the data lives, so N01 cannot tell when the switch happens. */
    public CompletableFuture<ClickHouse.Result> chart(Pipeline pipeline, String series, long fromUs, long toUs, int points) {
        Queries.Query q = Queries.chart(pipeline.variant().rollups(), ID, series, fromUs, toUs, points);
        if (route == Route.CENTRAL) return pipeline.query(ID, q);
        Map<String, Object> p = Map.of("step", q.params().get("step"), "from", q.params().get("from"),
                "to", q.params().get("to"), "channel", ClientFormat.theirName(series), "factor", ClientFormat.of(series).factor());
        return separateQueries.submit(ID, () -> separate.query(SEPARATE_CHART, p));
    }

    public synchronized Outcome start(Pipeline pipeline, boolean careful) throws Exception {
        if (route != Route.SEPARATE) throw new IllegalArgumentException("already moved");
        long began = System.nanoTime();
        long cutoff = System.currentTimeMillis() * 1000 + 1_000_000;
        cutoffUs = cutoff;
        route = Route.BOTH;
        // Readings from before the cut-off may still be on their way to the separate database.
        Thread.sleep(3_000);
        separateWrites.drain();

        int chunks = 0;
        if (careful) {
            handOverFinishedParts(cutoff);
            // Two ranges: the seeded history, and whatever was written live before the cut-off.
            chunks += verifyChunks(pipeline, History.START_US, History.START_US + History.LENGTH_US);
            long firstLive = number(separate, "SELECT toUnixTimestamp64Micro(min(at)) FROM telemetry WHERE at >= '2026-02-01'");
            if (firstLive > 0 && firstLive < cutoff) chunks += verifyChunks(pipeline, firstLive, cutoff);
        } else {
            central.query(translate(remote(separateHost, separate, "telemetry"), cutoff) + " SETTINGS max_threads = 8, max_insert_threads = 8",
                    Map.of(), LONG);
        }
        long rows = number(central, "SELECT count() FROM readings WHERE tenant = '" + ID + "' AND origin = 'moved'");
        route = Route.CENTRAL;
        return new Outcome(rows, (System.nanoTime() - began) / 1_000_000, chunks);
    }

    private void handOverFinishedParts(long cutoff) throws Exception {
        String tables = "TABLE readings PARTITION 'moved', TABLE readings_1s PARTITION 'moved'";
        String handoff = " File('move-" + cutoff + "')";
        dropMoved(separate);
        separate.query(translate("telemetry", cutoff), Map.of(), LONG);
        for (String table : TABLES) separate.query("OPTIMIZE TABLE " + table + " PARTITION 'moved' FINAL", Map.of(), LONG);
        separate.query("BACKUP " + tables + " TO" + handoff, Map.of(), LONG);
        central.query("RESTORE " + tables + " FROM" + handoff + " SETTINGS allow_non_empty_tables = 1", Map.of(), LONG);
        dropMoved(separate);
    }

    private static void dropMoved(ClickHouse db) throws Exception {
        for (String table : TABLES) db.query("ALTER TABLE " + table + " DROP PARTITION 'moved'", Map.of());
    }

    private int verifyChunks(Pipeline pipeline, long fromUs, long toUs) throws Exception {
        int chunks = 0;
        for (long from = fromUs; from < toUs; from += CHUNK_US) {
            long a = from;
            long b = Math.min(toUs, from + CHUNK_US);
            // Rows after the cut-off are written to both sides at slightly different moments, so only older ones are compared.
            String here = background(pipeline, () -> central.query(centralSum(a, b), Map.of(), LONG)).body();
            String there = separate.query(separateSum(a, b), Map.of(), LONG).body();
            if (!here.equals(there)) throw new IllegalStateException("chunk " + a + " differs: " + there + " vs " + here);
            chunks++;
        }
        return chunks;
    }

    /** Runs as a customer of its own called "move", so the scheduler treats the checks like any other neighbor. */
    private static ClickHouse.Result background(Pipeline pipeline, Callable<ClickHouse.Result> work) throws Exception {
        try {
            return pipeline.background("move", work).get();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    /** Compares everything on both sides. Call when no load is running. */
    public Check check(Pipeline pipeline) throws Exception {
        separateWrites.drain();
        pipeline.drain();
        String there = separate.query(separateSum(Long.MIN_VALUE, Long.MAX_VALUE), Map.of(), LONG).body().strip();
        String here = central.query(centralSum(Long.MIN_VALUE, Long.MAX_VALUE), Map.of(), LONG).body().strip();
        return new Check(Long.parseLong(there.split("\t")[0]), Long.parseLong(here.split("\t")[0]), here.equals(there));
    }

    private static String translate(String source, long cutoff) {
        return "INSERT INTO readings SELECT '" + ID + "', 'moved', " + ClientFormat.sqlSeries() + ", at, "
                + ClientFormat.sqlValue() + " FROM " + source + range("at", Long.MIN_VALUE, cutoff);
    }

    private static String separateSum(long from, long to) {
        return "SELECT count(), sum(cityHash64(" + ClientFormat.sqlSeries() + ", toUnixTimestamp64Micro(at), "
                + ClientFormat.sqlValue() + ")) FROM telemetry" + range("at", from, to);
    }

    private static String centralSum(long from, long to) {
        return "SELECT count(), sum(cityHash64(toString(series), toUnixTimestamp64Micro(ts), value)) FROM readings"
                + range("ts", from, to) + " AND tenant = '" + ID + "'";
    }

    private static String range(String column, long from, long to) {
        return " WHERE 1" + (from == Long.MIN_VALUE ? "" : " AND " + column + " >= fromUnixTimestamp64Micro(" + from + ")")
                + (to == Long.MAX_VALUE ? "" : " AND " + column + " < fromUnixTimestamp64Micro(" + to + ")");
    }

    /** Reads a table on another server directly, so the data does not pass through the gateway. */
    private static String remote(String host, ClickHouse db, String table) {
        return "remote('" + host + ":9000', default." + table + ", '" + db.user() + "', '"
                + db.password().replace("\\", "\\\\").replace("'", "\\'") + "')";
    }

    private static long number(ClickHouse db, String sql) throws Exception {
        return Long.parseLong(db.query(sql, Map.of(), LONG).body().strip());
    }

    @Override
    public void close() throws InterruptedException {
        separateWrites.close();
        separateQueries.close();
    }
}
