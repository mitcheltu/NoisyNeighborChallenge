package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SlotSchedulerTest {
    /** Queues five A jobs then one B job behind a blocked slot, and returns the order they ran in. */
    private static List<String> orderWithOneSlot(boolean fair) {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch gate = new CountDownLatch(1);
        try (SlotScheduler s = new SlotScheduler(1, 1, 100, 10_000, fair)) {
            List<CompletableFuture<?>> all = new ArrayList<>();
            all.add(s.submit("a", () -> { gate.await(); return null; }));
            for (int i = 0; i < 5; i++) all.add(s.submit("a", () -> order.add("a")));
            all.add(s.submit("b", () -> order.add("b")));
            gate.countDown();
            all.forEach(CompletableFuture::join);
        }
        return order;
    }

    @Test
    void sharedQueueMakesQuietTenantWaitForEverything() {
        assertEquals(List.of("a", "a", "a", "a", "a", "b"), orderWithOneSlot(false));
    }

    @Test
    void fairQueueLetsQuietTenantJumpTheBacklog() {
        assertTrue(orderWithOneSlot(true).indexOf("b") <= 1);
    }

    @Test
    void fairModeCapsSlotsPerTenant() {
        AtomicInteger now = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        try (SlotScheduler s = new SlotScheduler(4, 2, 100, 10_000, true)) {
            List<CompletableFuture<?>> all = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                all.add(s.submit("a", () -> {
                    peak.accumulateAndGet(now.incrementAndGet(), Math::max);
                    Thread.sleep(10);
                    return now.decrementAndGet();
                }));
            }
            all.forEach(CompletableFuture::join);
        }
        assertEquals(2, peak.get());
    }

    @Test
    void rejectsWhenQueueIsFull() {
        CountDownLatch gate = new CountDownLatch(1);
        try (SlotScheduler s = new SlotScheduler(1, 1, 1, 10_000, true)) {
            s.submit("a", () -> { gate.await(); return null; });
            s.submit("a", () -> null);
            CompletableFuture<Object> third = s.submit("a", () -> null);
            CompletionException e = assertThrows(CompletionException.class, third::join);
            assertTrue(e.getCause() instanceof SlotScheduler.RejectedException);
            gate.countDown();
        }
    }

    @Test
    void failedWorkFreesItsSlot() {
        try (SlotScheduler s = new SlotScheduler(1, 1, 10, 10_000, true)) {
            CompletableFuture<Object> bad = s.submit("a", () -> { throw new IllegalStateException("boom"); });
            assertThrows(CompletionException.class, bad::join);
            assertEquals("ok", s.submit("a", () -> "ok").join());
        }
    }
}
