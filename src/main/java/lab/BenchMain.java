package lab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;

/**
 * Usage: BenchMain quick|calibrate|full [REPEAT]. Appends every run to LAB_OUT/runs-MODE.csv as it finishes.
 * With REPEAT, full measures every case once, so the repeats can be spread over several machines.
 *
 * steps:   customers A, B and C. Techniques are added one at a time; "load" is how many vehicles A flies.
 * clients: "load" is the number of ordinary customers on one database, next to a moderately busy customer A.
 */
public final class BenchMain {
    private record Case(String phase, Variant variant, int load, int repeat) {}

    static final double MAX_LAG_MILLIS = 50;
    private static final int BUSY_LOAD = 5; // customer A in the clients phase
    private static final double CLIENT_QPS = 5;
    private static final List<Integer> CLIENTS = List.of(3, 6, 12, 24);

    private final String gateway = GatewayMain.env("LAB_GATEWAY");
    private final AdminClient admin = new AdminClient(gateway, GatewayMain.env("LAB_ADMIN_TOKEN"));
    private final Map<String, Flight> flights = GatewayMain.loadFlights(Path.of(GatewayMain.env("LAB_FLIGHTS")));

    private BenchMain() throws Exception {}

    public static void main(String[] args) throws Exception {
        String mode = args.length == 0 ? "quick" : args[0];
        int noisyLoad = Integer.parseInt(System.getenv().getOrDefault("LAB_NOISY_LOAD", "25"));
        String repeat = args.length < 2 ? "" : args[1];
        List<Integer> repeats = repeat.isEmpty() ? List.of(0, 1, 2, 3, 4) : List.of(Integer.parseInt(repeat));
        List<Case> cases = cases(mode, noisyLoad, repeats);
        boolean full = mode.equals("full");

        BenchMain bench = new BenchMain();
        Path csv = Path.of(GatewayMain.env("LAB_OUT")).resolve("runs-" + mode + (repeat.isEmpty() ? "" : "-" + repeat) + ".csv");
        Files.createDirectories(csv.getParent());
        Files.writeString(csv, BenchReport.CSV_HEADER);
        // Discarded: the first runs include JIT compilation and cold database caches.
        for (Variant v : List.of(Variant.SHARED, Variant.DEDICATED)) bench.measure(new Case("steps", v, 10, 0), 0, full ? 30 : 10);
        List<BenchReport.Run> runs = new ArrayList<>();
        for (Case c : cases) {
            BenchReport.Run run = bench.measure(c, full ? 5 : 2, full ? 30 : 8);
            runs.add(run);
            Files.writeString(csv, BenchReport.csv(run), java.nio.file.StandardOpenOption.APPEND);
            System.out.printf("%d/%d %s%n", runs.size(), cases.size(), run);
        }
        System.out.println(new BenchReport(runs).markdown(noisyLoad, CLIENTS));
        System.exit(0);
    }

    private static List<Case> cases(String mode, int noisyLoad, List<Integer> repeats) {
        List<Case> cases = new ArrayList<>();
        switch (mode) {
            case "quick" -> {
                for (Variant v : List.of(Variant.SHARED, Variant.FAIR)) cases.add(new Case("steps", v, noisyLoad, 0));
                for (Variant v : List.of(Variant.SHARED, Variant.FAIR)) cases.add(new Case("clients", v, 12, 0));
            }
            // The basic setup only, so the load is never picked by looking at which fix wins.
            case "calibrate" -> CLIENTS.forEach(n -> cases.add(new Case("clients", Variant.SHARED, n, 0)));
            case "full" -> {
                for (int r : repeats) {
                    for (Variant v : Variant.STEPS) for (int load : List.of(0, noisyLoad)) cases.add(new Case("steps", v, load, r));
                    for (Variant v : List.of(Variant.SHARED, Variant.FAIR)) for (int n : CLIENTS) cases.add(new Case("clients", v, n, r));
                }
                // Shuffled, so a slow spell on the machine does not land on one variant.
                Collections.shuffle(cases, new Random(42 + repeats.get(0)));
            }
            default -> throw new IllegalArgumentException("quick, calibrate or full");
        }
        return cases;
    }

    private BenchReport.Run measure(Case c, int warmup, int seconds) throws Exception {
        boolean growing = c.phase().equals("clients");
        admin.call("/admin/variant?name=" + c.variant().name() + (growing ? "&clients=" + c.load() : ""));
        LoadRunner.Spec spec = growing
                ? new LoadRunner.Spec(BUSY_LOAD, warmup, seconds, CLIENT_QPS, 0.4, c.repeat(), Tenants.clients(c.load()))
                : new LoadRunner.Spec(c.load(), warmup, seconds, 20, 0.4, c.repeat());
        LoadRunner.Result r = new LoadRunner(gateway, flights).run(spec, (tenant, body) -> {});
        Properties stats = admin.call("/admin/stats");

        List<String> problems = new ArrayList<>();
        if (r.lagP99() > MAX_LAG_MILLIS) problems.add("load generator fell behind");
        if (r.unansweredWrites() > 0) problems.add(r.unansweredWrites() + " writes got no answer");
        double delay = 0;
        double readRows = 0;
        long failures = 0;
        for (String t : spec.all()) {
            if (AdminClient.number(stats, t + ".accepted") != AdminClient.number(stats, t + ".stored")) problems.add("rows missing for " + t);
            if (t.equals(Tenants.NOISY)) continue;
            delay = Math.max(delay, AdminClient.number(stats, t + ".delayP99"));
            readRows += r.tenants().get(t).readRowsPerQuery() / spec.quiet().size();
            failures += r.tenants().get(t).failures();
        }
        return new BenchReport.Run(c.phase(), c.variant().name(), c.load(), c.repeat(), r.quiet().count(), r.quiet().p50(),
                r.quiet().p99(), delay, readRows, failures, r.tenants().get(Tenants.NOISY).latency().p99(),
                (long) AdminClient.number(stats, "a.rejected"), r.lagP99(), String.join("; ", problems));
    }
}
