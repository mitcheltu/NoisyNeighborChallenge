package lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * HTTP front door. /ingest and /query are the measured paths. /admin switches variants for the benchmark.
 * Only /api (see LiveDemo) is exposed to the internet, by the Caddyfile.
 */
public final class Gateway implements AutoCloseable {
    interface Handler { void handle(HttpExchange x, Map<String, String> params) throws Exception; }

    private final HttpServer server;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final Pipeline.Databases dbs;
    private final String adminToken;
    private volatile Pipeline pipeline;

    public Gateway(int port, Pipeline.Databases dbs, String adminToken) throws IOException {
        this.dbs = dbs;
        this.adminToken = adminToken;
        this.pipeline = new Pipeline(Variant.SHARED, dbs);
        this.server = HttpServer.create(new InetSocketAddress(port), 1024);
        server.setExecutor(threads);
        route("/ingest", this::ingest);
        route("/query", this::query);
        route("/admin/variant", admin((x, p) -> {
            use(Variant.named(p.get("name")));
            reply(x, 200, "ok");
        }));
        route("/admin/stats", admin((x, p) -> reply(x, 200, statsText())));
        server.start();
    }

    public int port() { return server.getAddress().getPort(); }

    public Pipeline pipeline() { return pipeline; }

    /** Switches variant and clears data from earlier runs. Call only while no load is running. */
    public synchronized void use(Variant variant) throws Exception {
        pipeline.close();
        Pipeline next = new Pipeline(variant, dbs);
        next.clearLive();
        pipeline = next;
    }

    void route(String path, Handler handler) {
        server.createContext(path, x -> {
            try {
                handler.handle(x, params(x));
            } catch (IllegalArgumentException e) {
                reply(x, 400, String.valueOf(e.getMessage()));
            } catch (IOException e) {
                // The client went away; there is nobody to answer.
            } catch (Exception e) {
                e.printStackTrace();
                reply(x, 500, "internal error");
            } finally {
                x.close();
            }
        });
    }

    private Handler admin(Handler handler) {
        return (x, p) -> {
            String given = x.getRequestHeaders().getFirst("X-Admin-Token");
            boolean ok = given != null && !adminToken.isEmpty() && MessageDigest.isEqual(
                    given.getBytes(StandardCharsets.UTF_8), adminToken.getBytes(StandardCharsets.UTF_8));
            if (ok) handler.handle(x, p);
            else reply(x, 403, "forbidden");
        };
    }

    private void ingest(HttpExchange x, Map<String, String> p) throws IOException {
        String tenant = tenant(p);
        byte[] body = x.getRequestBody().readAllBytes();
        int rows = 0;
        for (byte b : body) if (b == '\n') rows++;
        if (pipeline.ingest(tenant, body, rows)) reply(x, 202, "accepted");
        else reply(x, 429, "ingest queue full");
    }

    private void query(HttpExchange x, Map<String, String> p) throws IOException {
        Pipeline current = pipeline;
        String tenant = tenant(p);
        long from = Long.parseLong(p.get("from"));
        long to = Long.parseLong(p.get("to"));
        Queries.Query q = "vibration".equals(p.get("kind"))
                ? Queries.vibration(tenant, p.get("series"), from, to)
                : Queries.chart(current.variant().rollups(), tenant, p.get("series"), from, to, 400);
        try {
            ClickHouse.Result r = current.query(tenant, q).join();
            x.getResponseHeaders().set("X-Read-Rows", Long.toString(r.readRows()));
            reply(x, 200, r.body());
        } catch (CompletionException e) {
            boolean rejected = e.getCause() instanceof SlotScheduler.RejectedException;
            reply(x, rejected ? 429 : 502, e.getCause().getMessage());
        }
    }

    private static String tenant(Map<String, String> p) {
        String tenant = p.getOrDefault("tenant", "");
        if (!Tenants.ALL.contains(tenant)) throw new IllegalArgumentException("unknown tenant");
        return tenant;
    }

    /** key=value lines, readable with java.util.Properties. Waits for accepted rows to reach the database first. */
    private String statsText() throws Exception {
        Pipeline p = pipeline;
        p.drain();
        StringBuilder out = new StringBuilder();
        for (String t : Tenants.ALL) {
            IngestBuffer.Stats s = p.ingestStats(t);
            out.append(t).append(".accepted=").append(s.acceptedRows()).append('\n')
                    .append(t).append(".rejected=").append(s.rejectedRows()).append('\n')
                    .append(t).append(".lost=").append(s.lostRows()).append('\n')
                    .append(t).append(".delayP99=").append(s.delayMillis().summary().p99()).append('\n')
                    .append(t).append(".stored=").append(p.liveRows(t)).append('\n');
        }
        return out.toString();
    }

    static Map<String, String> params(HttpExchange x) {
        Map<String, String> out = new HashMap<>();
        String raw = x.getRequestURI().getRawQuery();
        if (raw == null) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) out.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
    }

    @Override
    public void close() throws InterruptedException {
        server.stop(0);
        threads.shutdownNow();
        pipeline.close();
    }
}
