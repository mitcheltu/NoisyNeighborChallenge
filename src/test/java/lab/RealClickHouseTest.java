package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Runs against the ch-test container. Set LAB_TEST_CH=http://localhost:18123 to enable. */
@EnabledIfEnvironmentVariable(named = "LAB_TEST_CH", matches = "http.*")
class RealClickHouseTest {
    private final ClickHouse db = new ClickHouse(System.getenv("LAB_TEST_CH"), "lab", "test");

    /** Five minutes of one signal at 10 Hz. */
    private static Flight flight() throws Exception {
        StringBuilder csv = new StringBuilder();
        for (int i = 0; i < 3000; i++) csv.append("accel_z,").append(i * 100_000L).append(',').append(i % 37).append('\n');
        return Flight.load(FlightTest.write(csv.toString()));
    }

    private static String data(ClickHouse.Result r) {
        return r.body().substring(r.body().indexOf("\"data\""), r.body().indexOf("\"rows\"")).replaceAll("\\s", "");
    }

    private ClickHouse.Result run(Queries.Query q) throws Exception { return db.query(q.sql(), q.params()); }

    @Test
    void rollupGivesTheSameChartFromFarFewerRows() throws Exception {
        History.seed(db, List.of("b"), Map.of("b", flight()));
        History.seed(db, List.of("b"), Map.of("b", flight())); // the second call must change nothing
        long from = History.START_US;
        long to = from + History.LENGTH_US;
        ClickHouse.Result raw = run(Queries.chart(false, "b", "v000/accel_z", from, to, 400));
        ClickHouse.Result rollup = run(Queries.chart(true, "b", "v000/accel_z", from, to, 400));
        assertTrue(data(raw).length() > 1000, raw.body());
        assertEquals(data(raw), data(rollup));
        assertTrue(rollup.readRows() * 5 < raw.readRows(), rollup.readRows() + " vs " + raw.readRows());
        assertTrue(run(Queries.vibration("b", "v000/accel_z", from, to)).body().contains("\"sd\""));
    }

    @Test
    void anAcknowledgedInsertIsVisibleInBothTablesWithTheRightTime() throws Exception {
        Pipeline.Databases same = new Pipeline.Databases(db, db, db);
        try (Pipeline p = new Pipeline(Variant.SHARED, same)) {
            p.clearLive();
            db.insertTsv("readings", "c\tlive\tv000/x\t1767225600123456\t4.5\n".getBytes(StandardCharsets.UTF_8));
            assertEquals(1, p.liveRows("c"));
            String where = " WHERE tenant = 'c' AND origin = 'live'";
            assertEquals("2026-01-01 00:00:00.123456", db.query("SELECT ts FROM readings" + where, Map.of()).body().strip());
            assertEquals("2026-01-01 00:00:00\t4.5\t4.5",
                    db.query("SELECT bucket, min_v, max_v FROM readings_1s" + where, Map.of()).body().strip());
            p.clearLive();
            assertEquals(0, p.liveRows("c"));
        }
    }
}
