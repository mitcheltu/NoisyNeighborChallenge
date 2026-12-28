package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Moves a customer from the ch-test-separate container to ch-test while it keeps writing. */
@EnabledIfEnvironmentVariable(named = "LAB_TEST_CH", matches = "http.*")
class MoveTest {
    private final ClickHouse db = new ClickHouse(System.getenv("LAB_TEST_CH"), "lab", "test");
    private final ClickHouse own = new ClickHouse(System.getenv("LAB_TEST_CH").replace("18123", "18124"), "lab", "test");

    private static Flight flight() throws Exception {
        StringBuilder csv = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            csv.append("accel_z,").append(i * 100_000L).append(',').append(i % 37 / 7.0).append('\n');
            csv.append("battery_v,").append(i * 100_000L).append(',').append(12 + i % 11 / 3.0).append('\n');
        }
        return Flight.load(FlightTest.write(csv.toString()));
    }

    private static String data(ClickHouse.Result r) {
        return r.body().substring(r.body().indexOf("\"data\""), r.body().indexOf("\"rows\"")).replaceAll("\\s", "");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void movesWithoutLosingARowWhileTheCustomerKeepsWriting(boolean careful) throws Exception {
        History.seed(db, List.of("c"), Map.of("c", flight()));
        Move.seed(own, db, "ch-test");
        try (Pipeline p = new Pipeline(Variant.FAIR, new Pipeline.Databases(db, db, db)); Move move = new Move(own, db, "ch-test-separate")) {
            move.reset();
            long historyFrom = History.START_US;
            long historyTo = History.START_US + 30 * 60_000_000L;
            String before = data(move.chart(p, "v000/accel_z", historyFrom, historyTo, 400).get());

            AtomicBoolean stop = new AtomicBoolean();
            Thread writer = new Thread(() -> {
                for (long n = 0; !stop.get(); n++) {
                    String row = "v000/IMU_AZ_G\t" + System.currentTimeMillis() * 1000 + "\t" + n / 3.0 + "\n";
                    while (!move.ingest(p, row.getBytes(StandardCharsets.UTF_8), 1)) Thread.onSpinWait();
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            writer.start();
            Thread.sleep(1500); // some live rows from before the move
            Move.Outcome moved = move.start(p, careful);
            Thread.sleep(500);
            stop.set(true);
            writer.join();

            Move.Check check = move.check(p);
            assertTrue(check.identical(), check.toString());
            assertTrue(check.centralRows() > moved.rows() && moved.rows() > 400_000, moved + " " + check);
            assertEquals(Move.Route.CENTRAL, move.route());
            assertEquals(before, data(move.chart(p, "v000/accel_z", historyFrom, historyTo, 400).get()));

            db.query("INSERT INTO readings SELECT tenant, origin, series, ts, value FROM readings WHERE tenant = 'n01' LIMIT 1", Map.of());
            assertFalse(move.check(p).identical(), "one duplicated row must be noticed");
            move.reset();
        }
    }
}
