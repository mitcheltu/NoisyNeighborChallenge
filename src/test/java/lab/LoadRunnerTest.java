package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LoadRunnerTest {
    private static LoadRunner.Result run(FakeClickHouse db, Gateway gateway, AtomicInteger charts) throws Exception {
        Flight flight = Flight.load(FlightTest.write("accel_z,0,1\naccel_z,50000,2\naccel_z,100000,3\n"));
        LoadRunner runner = new LoadRunner("http://localhost:" + gateway.port(), Map.of("a", flight, "b", flight, "c", flight));
        return runner.run(new LoadRunner.Spec(3, 1, 2, 10, 2, 7), (tenant, body) -> charts.incrementAndGet());
    }

    @Test
    void measuresOnlyAfterWarmupAndLosesNoRows() throws Exception {
        try (FakeClickHouse db = new FakeClickHouse();
             Gateway gateway = new Gateway(0, new Pipeline.Databases(db.client(), db.client(), db.client()), "t")) {
            AtomicInteger charts = new AtomicInteger();
            LoadRunner.Result r = run(db, gateway, charts);
            assertEquals(20, r.tenants().get("b").latency().count());
            assertEquals(12, r.tenants().get("a").latency().count());
            assertEquals(0, r.tenants().get("b").failures());
            assertEquals(1234, r.tenants().get("b").readRowsPerQuery());
            assertEquals(30, charts.get());
            assertEquals(0, r.unansweredWrites());
            gateway.pipeline().drain();
            for (String t : Tenants.ALL) {
                assertEquals(gateway.pipeline().ingestStats(t).acceptedRows(), db.rows(t));
            }
            assertTrue(db.rows("a") > 2 * db.rows("b"));
        }
    }

    @Test
    void addedCustomersNeedNoSetup() throws Exception {
        try (FakeClickHouse db = new FakeClickHouse();
             Gateway gateway = new Gateway(0, new Pipeline.Databases(db.client(), db.client(), db.client()), "t")) {
            Flight flight = Flight.load(FlightTest.write("accel_z,0,1\naccel_z,50000,2\naccel_z,100000,3\n"));
            LoadRunner runner = new LoadRunner("http://localhost:" + gateway.port(), Map.of("a", flight, "b", flight, "c", flight));
            LoadRunner.Result r = runner.run(new LoadRunner.Spec(1, 0, 2, 5, 1, 7, Tenants.clients(4)), (tenant, body) -> {});
            assertEquals(40, r.quiet().count());
            gateway.pipeline().drain();
            for (String t : Tenants.clients(4)) {
                assertTrue(db.rows(t) > 0);
                assertEquals(gateway.pipeline().ingestStats(t).acceptedRows(), db.rows(t));
            }
        }
    }

    @Test
    void failuresCountAsTheFullTimeout() throws Exception {
        try (FakeClickHouse db = new FakeClickHouse();
             Gateway gateway = new Gateway(0, new Pipeline.Databases(db.client(), db.client(), db.client()), "t")) {
            db.failQueries = true;
            LoadRunner.TenantResult b = run(db, gateway, new AtomicInteger()).tenants().get("b");
            assertEquals(20, b.failures());
            assertEquals(10_000, b.latency().p50());
        }
    }
}
