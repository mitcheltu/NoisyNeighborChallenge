package lab;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Starts the gateway: waits for the databases, seeds history, then serves. */
public final class GatewayMain {
    private GatewayMain() {}

    public static void main(String[] args) throws Exception {
        String user = env("LAB_CH_USER");
        String password = env("LAB_CH_PASSWORD");
        Pipeline.Databases dbs = new Pipeline.Databases(new ClickHouse(env("LAB_CH_POOLED"), user, password),
                new ClickHouse(env("LAB_CH_MAIN"), user, password), new ClickHouse(env("LAB_CH_NOISY"), user, password));
        Map<String, Flight> flights = loadFlights(Path.of(env("LAB_FLIGHTS")));
        for (ClickHouse db : List.of(dbs.pooled(), dbs.main(), dbs.noisy())) waitFor(db, "SELECT count() FROM readings_1s");
        History.seed(dbs.pooled(), Tenants.ALL, flights);
        History.seed(dbs.main(), Tenants.VICTIMS, flights);
        History.seed(dbs.noisy(), List.of(Tenants.NOISY), flights);
        History.seedClients(dbs.pooled());
        ClickHouse separate = new ClickHouse(env("LAB_CH_SEPARATE"), user, password);
        waitFor(separate, "SELECT 1");
        Move.seed(separate, dbs.pooled(), host("LAB_CH_POOLED"));
        Gateway gateway = new Gateway(8080, dbs, System.getenv().getOrDefault("LAB_ADMIN_TOKEN", ""));
        gateway.enableMove(new Move(separate, dbs.pooled(), host("LAB_CH_SEPARATE")));
        new LiveDemo(gateway, flights, Integer.parseInt(System.getenv().getOrDefault("LAB_LIVE_LOAD", "25")));
        System.out.println("gateway ready on " + gateway.port());
    }

    static Map<String, Flight> loadFlights(Path dir) throws Exception {
        Map<String, Flight> flights = new HashMap<>();
        for (String t : Tenants.ALL) flights.put(t, Flight.load(dir.resolve(t + ".csv.gz")));
        return flights;
    }

    private static String host(String name) { return java.net.URI.create(env(name)).getHost(); }

    static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) throw new IllegalStateException(name + " is not set");
        return value;
    }

    private static void waitFor(ClickHouse db, String probe) throws Exception {
        for (int i = 0; ; i++) {
            try {
                db.query(probe, Map.of());
                return;
            } catch (java.io.IOException e) {
                if (i == 60) throw e;
                Thread.sleep(1000);
            }
        }
    }
}
