package lab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

/** Usage: MoveBench REPEATS [FIRST_REPEAT]. Moves customer N01 into the central database under load, carefully and in bulk. */
public final class MoveBench {
    private static final int BEFORE_SECONDS = 15;
    private static final int TOTAL_SECONDS = 125;
    private static final int MIN_AFTER_SECONDS = 10;
    private static final List<String> QUIET = List.of("b", "c", Tenants.NEWCOMER);
    static final String CSV_HEADER = "method,repeat,rows_copied,move_seconds,chunks,others_p99_before_ms,others_p99_during_ms,"
            + "others_p99_after_ms,mover_p99_before_ms,mover_p99_after_ms,failed_queries,rows_separate,rows_central,checksums_match,problem\n";

    private MoveBench() {}

    public static void main(String[] args) throws Exception {
        int repeats = args.length == 0 ? 1 : Integer.parseInt(args[0]);
        int first = args.length < 2 ? 0 : Integer.parseInt(args[1]);
        String gateway = GatewayMain.env("LAB_GATEWAY");
        AdminClient admin = new AdminClient(gateway, GatewayMain.env("LAB_ADMIN_TOKEN"));
        Map<String, Flight> flights = GatewayMain.loadFlights(Path.of(GatewayMain.env("LAB_FLIGHTS")));
        Path csv = Path.of(GatewayMain.env("LAB_OUT")).resolve(args.length > 1 ? "moves-full-" + first + ".csv" : repeats == 1 ? "moves-quick.csv" : "moves-full.csv");
        Files.createDirectories(csv.getParent());
        Files.writeString(csv, CSV_HEADER);

        List<String> plan = new ArrayList<>();
        for (int r = first; r < first + repeats; r++) plan.addAll(List.of("careful," + r, "bulk," + r));
        Collections.shuffle(plan, new Random(42 + first));
        admin.call("/admin/variant?name=fair");
        admin.call("/admin/move/reset");
        new LoadRunner(gateway, flights).run(new LoadRunner.Spec(0, 0, 10, 20, 0, 9, QUIET), (t, b) -> {}); // discarded warm-up
        for (String step : plan) {
            String line = step + "," + run(gateway, admin, flights, step.split(",")[0], Integer.parseInt(step.split(",")[1])) + "\n";
            Files.writeString(csv, line, StandardOpenOption.APPEND);
            System.out.print(line);
        }
        admin.call("/admin/move/reset");
        System.exit(0);
    }

    private static String run(String gateway, AdminClient admin, Map<String, Flight> flights, String method, int repeat) throws Exception {
        admin.call("/admin/variant?name=fair");
        admin.call("/admin/move/reset");
        LoadRunner load = new LoadRunner(gateway, flights);
        long began = System.nanoTime();
        CompletableFuture<LoadRunner.Result> running = CompletableFuture.supplyAsync(() -> {
            try {
                return load.run(new LoadRunner.Spec(0, 0, TOTAL_SECONDS, 20, 0, repeat, QUIET), (t, b) -> {});
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        Thread.sleep(BEFORE_SECONDS * 1000L);
        long from = System.nanoTime();
        Properties moved = admin.once("/admin/move/start?method=" + method, Duration.ofMinutes(5));
        long to = System.nanoTime();
        LoadRunner.Result result = running.join();
        Properties check = admin.once("/admin/move/check", Duration.ofMinutes(5));

        List<String> problems = new ArrayList<>();
        if (result.lagP99() > BenchMain.MAX_LAG_MILLIS) problems.add("load generator fell behind");
        if (result.unansweredWrites() > 0) problems.add("writes got no answer");
        if (began + (TOTAL_SECONDS - MIN_AFTER_SECONDS) * 1_000_000_000L < to) problems.add("move did not leave time to measure after it");
        Samples others = new Samples();
        others.addAll(load.latency("b"));
        others.addAll(load.latency("c"));
        Samples mover = load.latency(Tenants.NEWCOMER);
        long failures = QUIET.stream().mapToLong(t -> result.tenants().get(t).failures()).sum();
        long end = System.nanoTime();
        return String.format(Locale.ROOT, "%s,%.1f,%s,%.1f,%.1f,%.1f,%.1f,%.1f,%d,%s,%s,%s,%s", moved.getProperty("rows"),
                AdminClient.number(moved, "millis") / 1000, moved.getProperty("chunks"),
                others.between(began, from).p99(), others.between(from, to).p99(), others.between(to, end).p99(),
                mover.between(began, from).p99(), mover.between(to, end).p99(), failures, check.getProperty("separate"),
                check.getProperty("central"), check.getProperty("identical"), String.join("; ", problems));
    }
}
