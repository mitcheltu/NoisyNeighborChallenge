package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GatewayTest {
    private FakeClickHouse pooled;
    private FakeClickHouse main;
    private FakeClickHouse noisy;
    private Gateway gateway;

    @BeforeEach
    void start() throws Exception {
        pooled = new FakeClickHouse();
        main = new FakeClickHouse();
        noisy = new FakeClickHouse();
        gateway = new Gateway(0, new Pipeline.Databases(pooled.client(), main.client(), noisy.client()), "secret");
    }

    @AfterEach
    void stop() throws Exception {
        gateway.close();
        pooled.close();
        main.close();
        noisy.close();
    }

    private HttpResponse<String> call(String path, String body, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + gateway.port() + path));
        if (body != null) b.POST(BodyPublishers.ofString(body));
        if (token != null) b.header("X-Admin-Token", token);
        return HttpClient.newHttpClient().send(b.build(), BodyHandlers.ofString());
    }

    @Test
    void writesReachTheSharedDatabaseAndStatsAgree() throws Exception {
        assertEquals(202, call("/ingest?tenant=a", "a\tlive\ts\t1\t1\na\tlive\ts\t2\t1\n", null).statusCode());
        String stats = call("/admin/stats", "", "secret").body();
        assertTrue(stats.contains("a.accepted=2\n"), stats);
        assertTrue(stats.contains("a.stored=2\n"), stats);
        assertEquals(2, pooled.rows("a"));
    }

    @Test
    void dedicatedVariantSendsOnlyTheNoisyTenantToItsOwnDatabase() throws Exception {
        assertEquals(200, call("/admin/variant?name=dedicated", "", "secret").statusCode());
        call("/ingest?tenant=a", "a\tlive\ts\t1\t1\n", null);
        call("/ingest?tenant=b", "b\tlive\ts\t1\t1\n", null);
        call("/admin/stats", "", "secret");
        assertEquals(1, noisy.rows("a"));
        assertEquals(1, main.rows("b"));
        assertEquals(0, pooled.rows("a") + pooled.rows("b") + main.rows("a") + noisy.rows("b"));
    }

    @Test
    void queryReturnsBodyAndRowsRead() throws Exception {
        HttpResponse<String> r = call("/query?kind=chart&tenant=b&series=v000/accel_x&from=0&to=60000000", null, null);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("[1, 2.5, 3.5]"));
        assertEquals("1234", r.headers().firstValue("X-Read-Rows").orElse(""));
    }

    @Test
    void databaseErrorsBecome502() throws Exception {
        pooled.failQueries = true;
        assertEquals(502, call("/query?tenant=b&series=s&from=0&to=1", null, null).statusCode());
    }

    @Test
    void rejectsBadInput() throws Exception {
        assertEquals(400, call("/ingest?tenant=zzz", "x\n", null).statusCode());
        assertEquals(400, call("/admin/variant?name=nope", "", "secret").statusCode());
        assertEquals(403, call("/admin/variant?name=fair", "", "wrong").statusCode());
        assertEquals(403, call("/admin/stats", "", null).statusCode());
    }
}
