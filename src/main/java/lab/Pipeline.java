package lab;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

/** The write and read paths for one variant. A lane is one database with its own ingest buffer and query slots. */
public final class Pipeline implements AutoCloseable {
    public record Databases(ClickHouse pooled, ClickHouse main, ClickHouse noisy) {}

    private record Lane(ClickHouse db, IngestBuffer ingest, SlotScheduler queries) {}

    // Totals across all lanes, so the dedicated variant gets no extra capacity.
    private static final int SLOTS = 4;
    private static final int MAX_QUEUED_ROWS = 600_000;
    private static final int BATCH_ROWS = 10_000;
    private static final long CYCLE_MILLIS = 200;
    private static final int MAX_QUEUED_QUERIES = 1_000;
    static final long MAX_WAIT_MILLIS = 10_000;

    private final Variant variant;
    private final List<String> tenants;
    private final List<Lane> lanes;

    public Pipeline(Variant variant, Databases dbs) { this(variant, dbs, Tenants.ALL); }

    /** Tenants are listed only to divide queue space and to report on; adding one needs no database change. */
    public Pipeline(Variant variant, Databases dbs, List<String> tenants) {
        this.variant = variant;
        this.tenants = List.copyOf(tenants);
        this.lanes = variant.dedicated()
                ? List.of(lane(dbs.main(), tenants.size() - 1, 2), lane(dbs.noisy(), 1, 2))
                : List.of(lane(dbs.pooled(), tenants.size(), 1));
    }

    private Lane lane(ClickHouse db, int tenants, int laneCount) {
        IngestBuffer ingest = new IngestBuffer(tsv -> db.insertTsv("readings", tsv), variant.perTenantIngest(),
                tenants, MAX_QUEUED_ROWS / laneCount, BATCH_ROWS / laneCount, CYCLE_MILLIS);
        int slots = SLOTS / laneCount;
        int cap = tenants == 1 ? slots : Math.max(1, slots / 2);
        return new Lane(db, ingest,
                new SlotScheduler(slots, cap, MAX_QUEUED_QUERIES, MAX_WAIT_MILLIS, variant.fairQueries()));
    }

    private Lane laneOf(String tenant) {
        return variant.dedicated() && tenant.equals(Tenants.NOISY) ? lanes.get(1) : lanes.get(0);
    }

    public Variant variant() { return variant; }

    public List<String> tenants() { return tenants; }

    public boolean ingest(String tenant, byte[] tsv, int rows) {
        return laneOf(tenant).ingest().offer(tenant, tsv, rows);
    }

    public CompletableFuture<ClickHouse.Result> query(String tenant, Queries.Query q) {
        Lane lane = laneOf(tenant);
        return lane.queries().submit(tenant, () -> lane.db().query(q.sql(), q.params()));
    }

    /** Runs maintenance work under its own name, so fair scheduling limits it like a customer. */
    public <T> CompletableFuture<T> background(String name, Callable<T> work) {
        return lanes.get(0).queries().submit(name, work);
    }

    public IngestBuffer.Stats ingestStats(String tenant) { return laneOf(tenant).ingest().stats(tenant); }

    public int queuedQueries(String tenant) { return laneOf(tenant).queries().queued(tenant); }

    public void drain() throws InterruptedException {
        for (Lane lane : lanes) lane.ingest().drain();
    }

    /** Rows in the database written since the last clearLive(). */
    public long liveRows(String tenant) throws Exception {
        String sql = "SELECT count() FROM readings WHERE origin = 'live' AND tenant = {tenant:String}";
        return Long.parseLong(laneOf(tenant).db().query(sql, Map.of("tenant", tenant)).body().strip());
    }

    /** Removes everything written during runs and keeps the seeded history. */
    public void clearLive() throws Exception {
        for (Lane lane : lanes) {
            lane.ingest().drain();
            for (String table : List.of("readings", "readings_1s")) {
                lane.db().query("ALTER TABLE " + table + " DROP PARTITION 'live'", Map.of());
            }
            lane.ingest().resetStats();
        }
    }

    @Override
    public void close() throws InterruptedException {
        for (Lane lane : lanes) {
            lane.ingest().close();
            lane.queries().close();
        }
    }
}
