package lab;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal client for ClickHouse's HTTP interface. */
public final class ClickHouse {
    public record Result(String body, long readRows) {}

    private static final Pattern READ_ROWS = Pattern.compile("\"read_rows\":\\s*\"?(\\d+)");
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private final String url;
    private final String user;
    private final String password;

    public ClickHouse(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
    }

    String url() { return url; }

    String user() { return user; }

    String password() { return password; }

    public Result query(String sql, Map<String, ?> params) throws IOException, InterruptedException {
        return query(sql, params, DEFAULT_TIMEOUT);
    }

    /** max_threads=1 keeps one query to one CPU core, so a slot means the same thing in every variant. */
    public Result query(String sql, Map<String, ?> params, Duration timeout) throws IOException, InterruptedException {
        StringBuilder target = new StringBuilder(url).append("/?wait_end_of_query=1&max_threads=1");
        params.forEach((k, v) -> target.append("&param_").append(k).append('=').append(encode(v.toString())));
        HttpResponse<String> r = send(target.toString(), sql.getBytes(StandardCharsets.UTF_8), timeout);
        Matcher m = READ_ROWS.matcher(r.headers().firstValue("X-ClickHouse-Summary").orElse(""));
        return new Result(r.body(), m.find() ? Long.parseLong(m.group(1)) : 0);
    }

    /** Precise parsing keeps every bit of a value, so checksums can be compared across databases. */
    public void insertTsv(String table, byte[] tsv) throws IOException, InterruptedException {
        String sql = "INSERT INTO " + table + " FORMAT TabSeparated";
        send(url + "/?wait_end_of_query=1&precise_float_parsing=1&query=" + encode(sql), tsv, DEFAULT_TIMEOUT);
    }

    private HttpResponse<String> send(String target, byte[] body, Duration timeout)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(target)).timeout(timeout)
                .header("X-ClickHouse-User", user).header("X-ClickHouse-Key", password)
                .POST(BodyPublishers.ofByteArray(body)).build();
        HttpResponse<String> response = http.send(request, BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("ClickHouse " + response.statusCode() + ": " + response.body().strip());
        }
        return response;
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
