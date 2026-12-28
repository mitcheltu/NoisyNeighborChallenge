package lab;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Fills a database with the same six hours of history on every machine, made by repeating each real flight. */
public final class History {
    public static final long START_US = 1_767_225_600_000_000L; // 2026-01-01T00:00:00Z
    public static final long LENGTH_US = 6 * 3600 * 1_000_000L;
    /** The many small customers get less history each, to keep the download-and-run size reasonable. */
    private static final long CLIENT_LENGTH_US = 3600 * 1_000_000L;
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

    static long lengthOf(String tenant) {
        return tenant.startsWith("k") ? CLIENT_LENGTH_US : LENGTH_US;
    }

    /** Copies the first hour of B's and C's history to customers K01, K02, ... The database must be seeded already. */
    public static void seedClients(ClickHouse db) throws Exception {
        String have = "SELECT count() FROM readings WHERE origin = 'clients'";
        String firstHour = " FROM readings WHERE origin = 'seed' AND ts < fromUnixTimestamp64Micro("
                + (START_US + CLIENT_LENGTH_US) + ") AND tenant = ";
        long expected = 0;
        for (String k : Tenants.clients(Tenants.MAX_CLIENTS)) {
            expected += count(db, "SELECT count()" + firstHour + "'" + Tenants.flightOf(k) + "'");
        }
        if (count(db, have) == expected) return;

        System.out.println("seeding " + expected + " rows for " + Tenants.MAX_CLIENTS + " more customers");
        for (String table : List.of("readings", "readings_1s")) {
            db.query("ALTER TABLE " + table + " DROP PARTITION 'clients'", Map.of());
        }
        for (String k : Tenants.clients(Tenants.MAX_CLIENTS)) {
            db.query("INSERT INTO readings SELECT '" + k + "', 'clients', series, ts, value" + firstHour + "'"
                    + Tenants.flightOf(k) + "'", Map.of(), Duration.ofMinutes(5));
        }
        for (String table : List.of("readings", "readings_1s")) {
            db.query("OPTIMIZE TABLE " + table + " PARTITION 'clients' FINAL", Map.of(), Duration.ofMinutes(15));
        }
        if (count(db, have) != expected) throw new IllegalStateException("customer history is incomplete");
    }

    private static long count(ClickHouse db, String sql) throws Exception {
        return Long.parseLong(db.query(sql, Map.of()).body().strip());
    }

    private static long loops(Flight f) { return LENGTH_US / f.loopUs(); }

    private static long seededRows(ClickHouse db) throws Exception {
        return count(db, "SELECT count() FROM readings WHERE origin = 'seed'");
    }
}
