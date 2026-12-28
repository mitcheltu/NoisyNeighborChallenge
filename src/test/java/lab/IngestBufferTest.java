package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

class IngestBufferTest {
    private static byte[] row(String s) { return (s + "\n").getBytes(StandardCharsets.UTF_8); }

    /** Blocks the first insert, queues ten A rows then one B row, and returns the batches inserted after it. */
    private static List<String> batchesAfterBacklog(boolean perTenant) throws Exception {
        List<String> batches = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        try (IngestBuffer b = new IngestBuffer(tsv -> {
            started.countDown();
            gate.await();
            batches.add(new String(tsv, StandardCharsets.UTF_8));
        }, perTenant, 2, 1000, 2, 1)) {
            b.offer("a", row("first"), 1);
            started.await();
            for (int i = 0; i < 10; i++) b.offer("a", row("a"), 1);
            b.offer("b", row("b"), 1);
            gate.countDown();
            b.drain();
        }
        return batches.subList(1, batches.size());
    }

    private static int batchHoldingB(List<String> batches) {
        for (int i = 0; i < batches.size(); i++) if (batches.get(i).contains("b")) return i;
        return -1;
    }

    @Test
    void sharedQueueDelaysQuietTenantBehindBacklog() throws Exception {
        assertEquals(5, batchHoldingB(batchesAfterBacklog(false)));
    }

    @Test
    void perTenantQueuePutsQuietTenantInNextBatch() throws Exception {
        assertEquals(0, batchHoldingB(batchesAfterBacklog(true)));
    }

    @Test
    void fullQueueRejectsOnlyTheNoisyTenant() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        try (IngestBuffer b = new IngestBuffer(tsv -> gate.await(), true, 2, 20, 1, 1)) {
            boolean lastA = true;
            for (int i = 0; i < 30; i++) lastA = b.offer("a", row("a"), 1);
            assertFalse(lastA);
            assertTrue(b.offer("b", row("b"), 1));
            assertTrue(b.stats("a").rejectedRows() > 0);
            assertEquals(0, b.stats("b").rejectedRows());
            gate.countDown();
        }
    }

    @Test
    void closeFlushesEverythingAccepted() throws Exception {
        List<String> batches = Collections.synchronizedList(new ArrayList<>());
        IngestBuffer b = new IngestBuffer(t -> batches.add(new String(t, StandardCharsets.UTF_8)), true, 2, 1000, 3, 5);
        for (int i = 0; i < 50; i++) b.offer("a", row("x"), 1);
        b.close();
        assertEquals(50, String.join("", batches).lines().count());
        assertEquals(50, b.stats("a").acceptedRows());
        assertEquals(50, b.stats("a").delayMillis().summary().count());
    }

    @Test
    void failedInsertCountsRowsAsLost() throws Exception {
        try (IngestBuffer b = new IngestBuffer(t -> { throw new java.io.IOException("down"); }, true, 2, 100, 10, 1)) {
            b.offer("a", row("x"), 1);
            b.drain();
            assertEquals(1, b.stats("a").lostRows());
        }
    }

    @Test
    void drainFinishesWhileNewWritesKeepArriving() throws Exception {
        try (IngestBuffer b = new IngestBuffer(tsv -> Thread.sleep(5), false, 1, 100_000, 100, 1)) {
            Thread writer = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    b.offer("a", row("a"), 1);
                    java.util.concurrent.locks.LockSupport.parkNanos(200_000);
                }
            });
            writer.setDaemon(true);
            writer.start();
            Thread.sleep(50);
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), b::drain);
            writer.interrupt();
            writer.join();
        }
    }
}
