package lab;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs queries on a fixed number of slots.
 *
 * fair = false: one first-in-first-out queue shared by all tenants.
 * fair = true:  one queue per tenant, served round-robin, and no tenant may hold more than perTenantCap slots.
 */
public final class SlotScheduler implements AutoCloseable {
    public static final class RejectedException extends RuntimeException {
        RejectedException(String message) { super(message); }
    }

    private record Task(long enqueuedNanos, Runnable run, Runnable expire) {}

    private final int slots;
    private final int keyCap;
    private final int maxQueued;
    private final long maxWaitNanos;
    private final boolean fair;
    private final ExecutorService pool;
    private final Map<String, ArrayDeque<Task>> queues = new HashMap<>();
    private final Map<String, Integer> running = new HashMap<>();
    private final ArrayDeque<String> ring = new ArrayDeque<>(); // keys that have queued work
    private int totalRunning;

    public SlotScheduler(int slots, int perTenantCap, int maxQueued, long maxWaitMillis, boolean fair) {
        this.slots = slots;
        this.keyCap = fair ? perTenantCap : slots;
        this.maxQueued = maxQueued;
        this.maxWaitNanos = maxWaitMillis * 1_000_000;
        this.fair = fair;
        this.pool = Executors.newFixedThreadPool(slots);
    }

    public <T> CompletableFuture<T> submit(String tenant, Callable<T> work) {
        CompletableFuture<T> result = new CompletableFuture<>();
        String key = fair ? tenant : "all";
        Task task = new Task(System.nanoTime(), () -> {
            try {
                result.complete(work.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        }, () -> result.completeExceptionally(new RejectedException("waited too long")));
        synchronized (this) {
            ArrayDeque<Task> queue = queues.computeIfAbsent(key, k -> new ArrayDeque<>());
            if (queue.size() >= maxQueued) {
                result.completeExceptionally(new RejectedException("queue full"));
                return result;
            }
            if (queue.isEmpty()) ring.addLast(key);
            queue.addLast(task);
            dispatch();
        }
        return result;
    }

    public synchronized int queued(String tenant) {
        ArrayDeque<Task> queue = queues.get(fair ? tenant : "all");
        return queue == null ? 0 : queue.size();
    }

    /** Fills free slots. Caller must hold the lock. */
    private void dispatch() {
        int skipped = 0;
        while (totalRunning < slots && skipped < ring.size()) {
            String key = ring.pollFirst();
            if (running.getOrDefault(key, 0) >= keyCap) {
                ring.addLast(key);
                skipped++;
                continue;
            }
            skipped = 0;
            ArrayDeque<Task> queue = queues.get(key);
            Task task = queue.pollFirst();
            if (!queue.isEmpty()) ring.addLast(key);
            running.merge(key, 1, Integer::sum);
            totalRunning++;
            pool.execute(() -> {
                try {
                    boolean expired = System.nanoTime() - task.enqueuedNanos() > maxWaitNanos;
                    (expired ? task.expire() : task.run()).run();
                } finally {
                    release(key);
                }
            });
        }
    }

    private synchronized void release(String key) {
        running.merge(key, -1, Integer::sum);
        totalRunning--;
        dispatch();
    }

    @Override
    public void close() {
        synchronized (this) {
            for (ArrayDeque<Task> queue : queues.values()) {
                queue.forEach(t -> t.expire().run());
                queue.clear();
            }
            ring.clear();
        }
        pool.shutdown();
    }
}
