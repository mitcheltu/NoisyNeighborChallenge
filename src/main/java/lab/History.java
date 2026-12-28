package lab;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Fills a database with the same six hours of history on every machine, made by repeating each real flight. */
public final class History {
    public static final long START_US = 1_767_225_600_000_000L; // 2026-01-01T00:00:00Z
    public static final long LENGTH_US = 6 * 3600 * 1_000_000L;
    private static final int LOOPS_PER_INSERT = 6;

    private History() {}

    public static void seed(ClickHouse db, List<String> tenants, Map<String, Flight> flights) throws Exception {
        long expected = 0;
        for (String t : tenants) expected += loops(flights.get(t)) * flights.get(t).rowsPerLoop();
        if (seededRows(db) == expected) return;

        System.out.println("seeding " + expected + " rows of history");
        db.query("ALTER TABLE readings DROP PARTITION 'seed'", Map.of());
        db.query("ALTER TABLE readings_1s DROP PARTITION 'seed'", Map.of());
        db.query("TRUNCATE TABLE flight_template", Map.of());
        for (String tenant : tenants) {
            Flight flight = flights.get(tenant);
            StringBuilder rows = new StringBuilder();
            flight.appendTsv(rows, tenant, "seed", "v000", 0, 0, flight.loopUs());
            db.insertTsv("flight_template", rows.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            for (long first = 0; first < loops(flight); first += LOOPS_PER_INSERT) {
                db.query("""
                        INSERT INTO readings
                        SELECT tenant, origin, series,
                               fromUnixTimestamp64Micro({start:Int64} + toInt64(n.number) * {loop:Int64} + offset_us), value
                        FROM flight_template CROSS JOIN numbers({first:UInt64}, {count:UInt64}) AS n
                        WHERE tenant = {tenant:String}""",
                        Map.of("start", START_US, "loop", flight.loopUs(), "first", first,
                                "count", Math.min(LOOPS_PER_INSERT, loops(flight) - first), "tenant", tenant),
                        Duration.ofMinutes(5));
            }
        }
        // Merge now so background merges of the seed do not run during measurements.
        for (String table : List.of("readings", "readings_1s")) {
            db.query("OPTIMIZE TABLE " + table + " FINAL", Map.of(), Duration.ofMinutes(15));
        }
        long actual = seededRows(db);
        if (actual != expected) throw new IllegalStateException("seeded " + actual + " rows, expected " + expected);
    }

    private static long loops(Flight f) { return LENGTH_US / f.loopUs(); }

    private static long seededRows(ClickHouse db) throws Exception {
        return Long.parseLong(db.query("SELECT count() FROM readings WHERE origin = 'seed'", Map.of()).body().strip());
    }
}
