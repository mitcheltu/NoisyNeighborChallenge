package lab;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/** Just enough of ClickHouse's HTTP interface to test the gateway without a database. */
final class FakeClickHouse implements AutoCloseable {
    final Map<String, AtomicLong> liveRows = new ConcurrentHashMap<>();
    volatile boolean failQueries;
    private final HttpServer server;

    FakeClickHouse() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 256);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", x -> {
            String url = URLDecoder.decode(x.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int status = 200;
            String reply = "";
            if (url.contains("query=INSERT INTO readings")) {
                body.lines().forEach(l -> liveRows.computeIfAbsent(l.split("\t")[0], t -> new AtomicLong()).incrementAndGet());
            } else if (body.contains("DROP PARTITION 'live'")) {
                liveRows.clear();
            } else if (body.contains("count()")) {
                String tenant = url.replaceAll(".*param_tenant=([a-z0-9]+).*", "$1");
                reply = liveRows.getOrDefault(tenant, new AtomicLong()) + "\n";
            } else if (failQueries) {
                status = 500;
                reply = "Code: 241. Memory limit exceeded";
            } else {
                x.getResponseHeaders().set("X-ClickHouse-Summary", "{\"read_rows\":\"1234\",\"read_bytes\":\"9\"}");
                reply = "{\n\"data\": [[1, 2.5, 3.5]]\n}\n";
            }
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) x.getResponseBody().write(bytes);
            x.close();
        });
        server.start();
    }

    ClickHouse client() {
        return new ClickHouse("http://localhost:" + server.getAddress().getPort(), "lab", "test");
    }

    long rows(String tenant) { return liveRows.getOrDefault(tenant, new AtomicLong()).get(); }

    @Override
    public void close() { server.stop(0); }
}
