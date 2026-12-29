package lab;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * Replays flights and queries against a gateway on a fixed schedule. Requests are sent when they are due even if
 * earlier ones have not finished, and latency counts from the due time. Waiting for replies first would hide the
 * worst delays (coordinated omission).
 */
public final class LoadRunner {
    /** noisyLoad is how many vehicles tenant A flies at once; 0 means A is silent. */
    public record Spec(int noisyLoad, int warmupSeconds, int measureSeconds, double victimQps,
                       double noisyQpsPerVehicle, long seed, List<String> quiet) {
        public Spec(int noisyLoad, int warmupSeconds, int measureSeconds, double victimQps, double noisyQpsPerVehicle, long seed) {
            this(noisyLoad, warmupSeconds, measureSeconds, victimQps, noisyQpsPerVehicle, seed, Tenants.VICTIMS);
        }

        List<String> all() {
            List<String> all = new ArrayList<>(List.of(Tenants.NOISY));
            all.addAll(quiet);
            return all;
        }
    }

    public record TenantResult(Samples.Summary latency, long failures, double readRowsPerQuery) {}

    /**
     * quiet covers every query of every customer except A. lagP99 is how late the generator itself sent requests.
     * A high value, or any write that got no answer, means the run cannot be trusted.
     */
    public record Result(Map<String, TenantResult> tenants, Samples.Summary quiet, double lagP99, long unansweredWrites) {}

    private record Due(long atNanos, String tenant, String kind, String series, long fromUs, long toUs, boolean live) {}

    private static final long TICK_MILLIS = 200;
    private static final long TIMEOUT_MILLIS = 10_000;
    private static final long MINUTE_US = 60_000_000L;
    private static final long STAGGER_US = 7_000_000L;
    private static final List<String> CHART_SERIES = List.of("accel_x", "accel_z", "battery_v", "altitude_m");

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final String gateway;
    private final Map<String, Flight> flights;
    private final Map<String, Samples> latency = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> failures = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> readRows = new ConcurrentHashMap<>();
    private final Samples lag = new Samples();
    private final AtomicLong unansweredWrites = new AtomicLong();

    public LoadRunner(String gateway, Map<String, Flight> flights) {
        this.gateway = gateway;
        this.flights = flights;
        Tenants.ALL.forEach(this::track);
    }

    private void track(String tenant) {
        latency.putIfAbsent(tenant, new Samples());
        failures.putIfAbsent(tenant, new AtomicLong());
        readRows.putIfAbsent(tenant, new AtomicLong());
    }

    public Samples latency(String tenant) { return latency.get(tenant); }

    /** Runs one load test. onLiveChart receives (tenant, chart JSON) for each finished live chart query. */
    public Result run(Spec spec, BiConsumer<String, String> onLiveChart) throws InterruptedException {
        spec.all().forEach(this::track);
        long startNanos = System.nanoTime() + 200_000_000;
        long startUs = System.currentTimeMillis() * 1000 + 200_000;
        long seconds = spec.warmupSeconds() + spec.measureSeconds();
        long measureFrom = spec.warmupSeconds() * 1_000_000_000L;

        Thread writer = new Thread(() -> writeLoop(spec, startNanos, startUs, seconds), "load-writer");
        writer.start();

        List<CompletableFuture<?>> pending = new ArrayList<>();
        for (Due due : schedule(spec, startUs, seconds)) {
            sleepUntil(startNanos + due.atNanos());
            boolean measured = due.atNanos() >= measureFrom;
            if (measured) lag.add((System.nanoTime() - startNanos - due.atNanos()) / 1e6);
            pending.add(send(due, startNanos + due.atNanos(), measured, onLiveChart));
        }
        writer.join();
        pending.forEach(CompletableFuture::join);

        Map<String, TenantResult> out = new ConcurrentHashMap<>();
        for (String t : spec.all()) {
            Samples.Summary s = latency.get(t).summary();
            long ok = s.count() - failures.get(t).get();
            out.put(t, new TenantResult(s, failures.get(t).get(), ok == 0 ? 0 : (double) readRows.get(t).get() / ok));
        }
        Samples quiet = new Samples();
        spec.quiet().forEach(t -> quiet.addAll(latency.get(t)));
        return new Result(out, quiet.summary(), lag.summary().p99(), unansweredWrites.get());
    }

    private static List<Due> schedule(Spec spec, long startUs, long seconds) {
        Random random = new Random(spec.seed());
        List<Due> all = new ArrayList<>();
        for (String t : spec.quiet()) addQueries(all, t, spec.victimQps(), seconds, startUs, random);
        addQueries(all, Tenants.NOISY, spec.noisyLoad() * spec.noisyQpsPerVehicle(), seconds, startUs, random);
        all.sort(Comparator.comparingLong(Due::atNanos));
        return all;
    }

    private static void addQueries(List<Due> all, String tenant, double qps, long seconds, long startUs, Random random) {
        boolean noisy = tenant.equals(Tenants.NOISY);
        long count = Math.round(qps * seconds);
        double phase = random.nextDouble();
        for (int i = 0; i < count; i++) {
            long at = (long) ((i + phase) / qps * 1e9);
            String series = "v000/" + CHART_SERIES.get(random.nextInt(CHART_SERIES.size()));
            if (noisy && i % 2 == 0) {
                all.add(new Due(at, tenant, "chart", series, History.START_US, History.START_US + History.LENGTH_US, false));
            } else if (noisy) {
                all.add(history(at, tenant, "vibration", "v000/accel_z", 180 * MINUTE_US, random));
            } else if (i % 2 == 0) {
                long now = startUs + at / 1000;
                all.add(new Due(at, tenant, "chart", liveSeries(tenant), now - MINUTE_US, now, true));
            } else {
                all.add(history(at, tenant, "chart", series, 30 * MINUTE_US, random));
            }
        }
    }

    /** A window at a random place in the seeded history, so repeated queries do not all hit the same blocks. */
    private static Due history(long at, String tenant, String kind, String series, long lengthUs, Random random) {
        long from = History.START_US + (long) (random.nextDouble() * (History.lengthOf(tenant) - lengthUs));
        return new Due(at, tenant, kind, series, from, from + lengthUs, false);
    }

    /** The signal each customer's panel shows. */
    static String liveSeries(String tenant) {
        return Tenants.flightOf(tenant).equals("b") ? "v000/battery_v" : "v000/altitude_m";
    }

    private CompletableFuture<?> send(Due due, long dueNanos, boolean measured, BiConsumer<String, String> onLiveChart) {
        String url = gateway + "/query?kind=" + due.kind() + "&tenant=" + due.tenant() + "&from=" + due.fromUs()
                + "&to=" + due.toUs() + "&series=" + URLEncoder.encode(due.series(), StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMillis(TIMEOUT_MILLIS)).build();
        return http.sendAsync(request, BodyHandlers.ofString()).handle((response, error) -> {
            double millis = (System.nanoTime() - dueNanos) / 1e6;
            boolean ok = error == null && response.statusCode() == 200;
            if (measured) {
                // A failed query counts as the full timeout, so rejecting work can never look fast.
                latency.get(due.tenant()).add(ok ? millis : Math.max(millis, TIMEOUT_MILLIS));
                if (ok) readRows.get(due.tenant()).addAndGet(readRowsOf(response));
                else failures.get(due.tenant()).incrementAndGet();
            }
            if (ok && due.live()) onLiveChart.accept(due.tenant(), response.body());
            return null;
        });
    }

    private static long readRowsOf(HttpResponse<String> response) {
        return response.headers().firstValueAsLong("X-Read-Rows").orElse(0);
    }

    private void writeLoop(Spec spec, long startNanos, long startUs, long seconds) {
        List<CompletableFuture<?>> pending = new ArrayList<>();
        try {
            long ticks = seconds * 1000 / TICK_MILLIS;
            int fleet = spec.noisyLoad() + spec.quiet().size();
            for (long tick = 0; tick < ticks; tick++) {
                int sent = 0;
                for (String t : spec.all()) {
                    int vehicles = t.equals(Tenants.NOISY) ? spec.noisyLoad() : 1;
                    for (int v = 0; v < vehicles; v++) {
                        // Spread over the tick. One burst would hold up the queries that share this processor core.
                        sleepUntil(startNanos + ((tick + 1) * fleet + sent++) * TICK_MILLIS * 1_000_000 / fleet);
                        pending.add(sendTick(t, v, tick, startUs));
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        pending.forEach(CompletableFuture::join);
    }

    /** Each vehicle starts at a different point in the flight, so copies do not move in lockstep. */
    private CompletableFuture<?> sendTick(String tenant, int vehicle, long tick, long startUs) {
        long skew = vehicle * STAGGER_US;
        long from = skew + tick * TICK_MILLIS * 1000;
        StringBuilder rows = new StringBuilder(8192);
        int count = flights.get(Tenants.flightOf(tenant)).appendTsv(rows, tenant, "live", String.format("v%03d", vehicle),
                startUs - skew, from, from + TICK_MILLIS * 1000);
        if (count == 0) return CompletableFuture.completedFuture(null);
        String body = tenant.equals(Tenants.NEWCOMER) ? ClientFormat.toTheirs(rows) : rows.toString();
        HttpRequest request = HttpRequest.newBuilder(URI.create(gateway + "/ingest?tenant=" + tenant))
                .timeout(Duration.ofMillis(TIMEOUT_MILLIS)).POST(BodyPublishers.ofString(body)).build();
        // Rejected writes (429) are counted by the gateway; see /admin/stats.
        return http.sendAsync(request, BodyHandlers.discarding()).handle((response, error) -> {
            if (error != null) unansweredWrites.incrementAndGet();
            return null;
        });
    }

    private static void sleepUntil(long nanos) throws InterruptedException {
        long left = nanos - System.nanoTime();
        if (left > 0) Thread.sleep(left / 1_000_000, (int) (left % 1_000_000));
    }
}
