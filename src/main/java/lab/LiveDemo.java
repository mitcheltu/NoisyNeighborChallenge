package lab;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** The public page's API. One small, fixed run at a time; every visitor watches the same one. */
public final class LiveDemo {
    private static final List<String> PUBLIC_VARIANTS = List.of("shared", "fair", "dedicated");
    private static final int QUIET_SECONDS = 10;
    private static final int NOISY_SECONDS = 30;
    private static final int COOLDOWN_SECONDS = 10;
    private static final int MAX_WATCHERS = 200;

    private final Gateway gateway;
    private final Map<String, Flight> flights;
    private final int noisyLoad;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicInteger watchers = new AtomicInteger();
    private final Map<String, String> charts = new ConcurrentHashMap<>();
    private volatile LoadRunner runner;
    private volatile String phase = "idle";

    public LiveDemo(Gateway gateway, Map<String, Flight> flights, int noisyLoad) {
        this.gateway = gateway;
        this.flights = flights;
        this.noisyLoad = noisyLoad;
        gateway.route("/api/run", this::start);
        gateway.route("/api/events", this::events);
    }

    private void start(HttpExchange x, Map<String, String> p) throws IOException {
        String name = p.getOrDefault("variant", "");
        if (!x.getRequestMethod().equals("POST") || !PUBLIC_VARIANTS.contains(name)) {
            Gateway.reply(x, 400, "POST with variant=shared, fair or dedicated");
        } else if (!busy.compareAndSet(false, true)) {
            Gateway.reply(x, 409, "a run is already in progress");
        } else {
            new Thread(() -> run(Variant.named(name)), "live-run").start();
            Gateway.reply(x, 202, "started");
        }
    }

    private void run(Variant variant) {
        try {
            charts.clear();
            gateway.use(variant);
            phase = "quiet";
            runner = new LoadRunner("http://localhost:" + gateway.port(), flights);
            runner.run(new LoadRunner.Spec(0, 0, QUIET_SECONDS, 10, 0, 1), charts::put);
            phase = "noisy";
            runner.run(new LoadRunner.Spec(noisyLoad, 0, NOISY_SECONDS, 10, 0.4, 2), charts::put);
            phase = "cooldown";
            Thread.sleep(COOLDOWN_SECONDS * 1000L);
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            phase = "idle";
            busy.set(false);
        }
    }

    private void events(HttpExchange x, Map<String, String> p) throws IOException, InterruptedException {
        if (watchers.incrementAndGet() > MAX_WATCHERS) {
            watchers.decrementAndGet();
            Gateway.reply(x, 503, "too many watchers");
            return;
        }
        try {
            x.getResponseHeaders().set("Content-Type", "text/event-stream");
            x.getResponseHeaders().set("Cache-Control", "no-cache");
            x.sendResponseHeaders(200, 0);
            OutputStream out = x.getResponseBody();
            while (true) {
                out.write(("data: " + frame() + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(500);
            }
        } finally {
            watchers.decrementAndGet();
        }
    }

    String frame() {
        Pipeline p = gateway.pipeline();
        LoadRunner r = runner;
        StringBuilder out = new StringBuilder("{\"phase\":\"" + phase + "\",\"variant\":\"" + p.variant().name()
                + "\",\"at\":" + System.currentTimeMillis() + ",\"tenants\":{");
        for (String t : Tenants.ALL) {
            IngestBuffer.Stats s = p.ingestStats(t);
            if (!t.equals(Tenants.ALL.get(0))) out.append(',');
            out.append('"').append(t).append("\":{\"p99\":").append(r == null ? 0 : r.latency(t).recent(5000).p99())
                    .append(",\"delay\":").append(s.delayMillis().recent(5000).p99())
                    .append(",\"queued\":").append(p.queuedQueries(t))
                    .append(",\"accepted\":").append(s.acceptedRows())
                    .append(",\"rejected\":").append(s.rejectedRows())
                    .append(",\"chart\":").append(charts.getOrDefault(t, "null").replace('\n', ' ')).append('}');
        }
        return out.append("}}").toString();
    }
}
