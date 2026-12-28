package lab;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.Properties;

/** Calls the gateway's /admin endpoints for the benchmarks. */
final class AdminClient {
    private final HttpClient http = HttpClient.newHttpClient();
    private final String gateway;
    private final String token;

    AdminClient(String gateway, String token) {
        this.gateway = gateway;
        this.token = token;
    }

    /** Retries, so a gateway restart costs one run (its row counts no longer match, which flags it), not the benchmark. */
    Properties call(String path) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                return once(path, Duration.ofSeconds(60));
            } catch (IOException e) {
                if (attempt == 12) throw e;
                System.err.println(path + " failed, retrying: " + e);
                Thread.sleep(5_000);
            }
        }
    }

    Properties once(String path, Duration timeout) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(gateway + path)).timeout(timeout)
                .header("X-Admin-Token", token).POST(BodyPublishers.noBody()).build(), BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException(path + ": " + r.statusCode() + " " + r.body());
        Properties out = new Properties();
        out.load(new StringReader(r.body()));
        return out;
    }

    static double number(Properties p, String key) { return Double.parseDouble(p.getProperty(key, "0")); }
}
