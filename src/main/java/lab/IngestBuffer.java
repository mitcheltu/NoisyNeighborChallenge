package lab;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Collects small writes and inserts them in batches, one batch at most every cycleMillis.
 *
 * perTenant = false: one bounded queue, so a backlog from one tenant delays everybody.
 * perTenant = true:  one bounded queue per tenant. Each batch takes one chunk per tenant in turn, so unused room
 *                    still goes to whoever needs it. Total memory is the same in both modes.
 */
public final class IngestBuffer implements AutoCloseable {
    public interface Sink { void insert(byte[] tsv) throws Exception; }

    /** delayMillis is the time from a chunk's arrival to the database acknowledging it. */
    public record Stats(long acceptedRows, long rejectedRows, long lostRows, Samples delayMillis) {}

    private record Chunk(String tenant, byte[] tsv, int rows, long arrivedNanos) {}

    private static final class Counters {
        long accepted, rejected, lost;
        final Samples delay = new Samples();
    }

    private final Sink sink;
    private final boolean perTenant;
    private final int maxRowsPerQueue;
    private final int batchRows;
    private final long cycleMillis;
    private final Map<String, ArrayDeque<Chunk>> queues = new HashMap<>();
    private final Map<String, Integer> queuedRows = new HashMap<>();
    private final ArrayDeque<String> ring = new ArrayDeque<>();
    private final Map<String, Counters> counters = new ConcurrentHashMap<>();
    private final Thread flusher;
    private List<Chunk> inserting;
    private volatile boolean closed;

    public IngestBuffer(Sink sink, boolean perTenant, int tenants, int maxTotalRows, int batchRows, long cycleMillis) {
        this.sink = sink;
        this.perTenant = perTenant;
        this.maxRowsPerQueue = perTenant ? maxTotalRows / tenants : maxTotalRows;
        this.batchRows = batchRows;
        this.cycleMillis = cycleMillis;
        this.flusher = new Thread(this::run, "ingest-flusher");
        flusher.start();
    }

    /** Returns false when the queue is full; the caller must tell the sender to back off. */
    public synchronized boolean offer(String tenant, byte[] tsv, int rows) {
        Counters c = counters.computeIfAbsent(tenant, t -> new Counters());
        String key = perTenant ? tenant : "all";
        int have = queuedRows.getOrDefault(key, 0);
        if (closed || have + rows > maxRowsPerQueue) {
            c.rejected += rows;
            return false;
        }
        ArrayDeque<Chunk> queue = queues.computeIfAbsent(key, k -> new ArrayDeque<>());
        if (queue.isEmpty()) ring.addLast(key);
        queue.addLast(new Chunk(tenant, tsv, rows, System.nanoTime()));
        queuedRows.put(key, have + rows);
        c.accepted += rows;
        return true;
    }

    public synchronized Stats stats(String tenant) {
        Counters c = counters.computeIfAbsent(tenant, t -> new Counters());
        return new Stats(c.accepted, c.rejected, c.lost, c.delay);
    }

    public synchronized void resetStats() {
        counters.clear();
    }

    /** Blocks until everything accepted so far has been inserted. Later writes do not extend the wait. */
    public synchronized void drain() throws InterruptedException {
        long mark = System.nanoTime();
        while (oldestPendingIsBefore(mark)) wait(50);
    }

    private boolean oldestPendingIsBefore(long mark) {
        if (inserting != null && inserting.stream().anyMatch(c -> c.arrivedNanos() - mark <= 0)) return true;
        return queues.values().stream().anyMatch(q -> !q.isEmpty() && q.peekFirst().arrivedNanos() - mark <= 0);
    }

    private synchronized List<Chunk> nextBatch() {
        List<Chunk> batch = new ArrayList<>();
        int rows = 0;
        while (rows < batchRows && !ring.isEmpty()) {
            String key = ring.pollFirst();
            ArrayDeque<Chunk> queue = queues.get(key);
            Chunk chunk = queue.pollFirst();
            if (!queue.isEmpty()) ring.addLast(key);
            queuedRows.merge(key, -chunk.rows(), Integer::sum);
            rows += chunk.rows();
            batch.add(chunk);
        }
        inserting = batch.isEmpty() ? null : batch;
        return batch;
    }

    private void run() {
        while (true) {
            long started = System.nanoTime();
            List<Chunk> batch = nextBatch();
            if (batch.isEmpty() && closed) return;
            if (!batch.isEmpty()) insert(batch);
            long left = cycleMillis - (System.nanoTime() - started) / 1_000_000;
            pause(left);
        }
    }

    /** Waits on the lock instead of sleeping, so close() can end the pause without interrupting an insert. */
    private synchronized void pause(long millis) {
        if (millis <= 0 || closed) return;
        try {
            wait(millis);
        } catch (InterruptedException e) {
            closed = true;
        }
    }

    private void insert(List<Chunk> batch) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Chunk c : batch) body.writeBytes(c.tsv());
        boolean ok = false;
        try {
            sink.insert(body.toByteArray());
            ok = true;
        } catch (Exception e) {
            // Not retried: a timed-out insert may have been applied, and a retry would then duplicate rows.
            System.err.println("insert failed, " + batch.size() + " chunks lost: " + e);
        }
        long now = System.nanoTime();
        synchronized (this) {
            for (Chunk c : batch) {
                Counters n = counters.computeIfAbsent(c.tenant(), t -> new Counters());
                if (ok) n.delay.add((now - c.arrivedNanos()) / 1e6);
                else n.lost += c.rows();
            }
            inserting = null;
            notifyAll();
        }
    }

    @Override
    public void close() throws InterruptedException {
        synchronized (this) {
            closed = true;
            notifyAll();
        }
        flusher.join();
    }
}
