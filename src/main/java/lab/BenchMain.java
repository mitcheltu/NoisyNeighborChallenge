package lab;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;

/** Usage: BenchMain quick|full. Writes results.json and results.md to LAB_OUT. */
public final class BenchMain {
    private record Case(String phase, Variant variant, int load, int repeat) {}

    private static final List<Variant> MODES = List.of(Variant.SHARED, Variant.FAIR, Variant.DEDICATED);
    private static final double TARGET_MILLIS = 200;
    private static final double MAX_LAG_MILLIS = 50;

    private final HttpClient http = HttpClient.newHttpClient();
    private final String gateway = GatewayMain.env("LAB_GATEWAY");
    private final String token = GatewayMain.env("LAB_ADMIN_TOKEN");
    private final Map<String, Flight> flights = GatewayMain.loadFlights(Path.of(GatewayMain.env("LAB_FLIGHTS")));

    private BenchMain() throws Exception {}

    public static void main(String[] args) throws Exception {
        boolean quick = args.length == 0 || args[0].equals("quick");
        List<Variant> steps = quick ? List.of(Variant.SHARED, Variant.FAIR) : Variant.STEPS;
        // Stops at 50: at 100 the load generator itself cannot keep up on one core, so those runs measure nothing.
        List<Integer> loads = quick ? List.of() : List.of(1, 5, 10, 25, 50);
        int repeats = quick ? 1 : 5;
        int noisyLoad = Integer.parseInt(System.getenv().getOrDefault("LAB_NOISY_LOAD", "25"));

        List<Case> cases = new ArrayList<>();
        for (int r = 0; r < repeats; r++) {
            for (Variant v : steps) for (int load : List.of(0, noisyLoad)) cases.add(new Case("steps", v, load, r));
            for (Variant v : quick ? List.<Variant>of() : MODES) for (int load : loads) cases.add(new Case("sweep", v, load, r));
        }
        // Shuffled, so a slow spell on the machine does not land on one variant.
        Collections.shuffle(cases, new Random(42));

        BenchMain bench = new BenchMain();
        // Discarded: the first runs include JIT compilation and cold database caches.
        for (Variant v : List.of(Variant.SHARED, Variant.DEDICATED)) bench.measure(new Case("warmup", v, 10, 0), 0, quick ? 10 : 30);
        List<BenchReport.Run> runs = new ArrayList<>();
        for (Case c : cases) {
            BenchReport.Run run = bench.measure(c, quick ? 2 : 5, quick ? 8 : 30);
            runs.add(run);
            System.out.printf("%d/%d %s%n", runs.size(), cases.size(), run);
        }

        BenchReport report = new BenchReport(runs);
        List<String> stepNames = steps.stream().map(Variant::name).toList();
        List<String> modeNames = quick ? List.of() : MODES.stream().map(Variant::name).toList();
        Path out = Path.of(GatewayMain.env("LAB_OUT"));
        Files.createDirectories(out);
        String machine = System.getenv().getOrDefault("LAB_MACHINE", "unspecified machine");
        String markdown = report.markdown(stepNames, noisyLoad, modeNames, loads, TARGET_MILLIS);
        Files.writeString(out.resolve(quick ? "quick.md" : "results.md"), markdown);
        Files.writeString(out.resolve(quick ? "quick.json" : "results.json"),
                report.json(stepNames, noisyLoad, modeNames, loads, TARGET_MILLIS, machine));
        System.out.println(markdown);
        System.exit(runs.stream().allMatch(r -> r.problem().isEmpty()) ? 0 : 1);
    }

    private BenchReport.Run measure(Case c, int warmup, int seconds) throws Exception {
        admin("/admin/variant?name=" + c.variant().name());
        LoadRunner.Result r = new LoadRunner(gateway, flights).run(
                new LoadRunner.Spec(c.load(), warmup, seconds, 20, 0.4, c.repeat()), (tenant, body) -> {});
        Properties stats = new Properties();
        stats.load(new StringReader(admin("/admin/stats")));

        List<String> problems = new ArrayList<>();
        if (r.lagP99() > MAX_LAG_MILLIS) problems.add("load generator fell behind");
        if (r.unansweredWrites() > 0) problems.add(r.unansweredWrites() + " writes got no answer");
        for (String t : Tenants.ALL) {
            if (number(stats, t + ".accepted") != number(stats, t + ".stored")) problems.add("rows missing for " + t);
        }
        LoadRunner.TenantResult b = r.tenants().get("b");
        LoadRunner.TenantResult v = r.tenants().get("c");
        return new BenchReport.Run(c.phase(), c.variant().name(), c.load(), c.repeat(),
                Math.max(b.latency().p50(), v.latency().p50()), Math.max(b.latency().p99(), v.latency().p99()),
                Math.max(number(stats, "b.delayP99"), number(stats, "c.delayP99")),
                (b.readRowsPerQuery() + v.readRowsPerQuery()) / 2, b.failures() + v.failures(),
                r.tenants().get(Tenants.NOISY).latency().p99(), (long) number(stats, "a.rejected"),
                String.join("; ", problems));
    }

    private static double number(Properties p, String key) { return Double.parseDouble(p.getProperty(key)); }

    /** Retries, so a gateway restart costs one run (its row counts no longer match, which flags it), not the benchmark. */
    private String admin(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(gateway + path)).timeout(Duration.ofSeconds(60))
                .header("X-Admin-Token", token).POST(BodyPublishers.noBody()).build();
        for (int attempt = 1; ; attempt++) {
            try {
                HttpResponse<String> r = http.send(request, BodyHandlers.ofString());
                if (r.statusCode() != 200) throw new IllegalStateException(path + ": " + r.statusCode() + " " + r.body());
                return r.body();
            } catch (IOException e) {
                if (attempt == 12) throw e;
                System.err.println(path + " failed, retrying: " + e);
                Thread.sleep(5_000);
            }
        }
    }
}
