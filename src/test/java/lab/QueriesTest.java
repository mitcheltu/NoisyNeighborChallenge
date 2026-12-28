package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class QueriesTest {
    @Test
    void widensRangeToWholeSteps() {
        Queries.Query q = Queries.chart(false, "b", "v000/accel_x", 10_500_000, 69_200_000, 10);
        assertEquals(6L, q.params().get("step"));
        assertEquals(6_000_000L, q.params().get("from"));
        assertEquals(72_000_000L, q.params().get("to"));
    }

    @Test
    void neverStepsBelowOneSecond() {
        assertEquals(1L, Queries.chart(true, "b", "s", 0, 2_000_000, 400).params().get("step"));
    }

    @Test
    void rollupFlagPicksTheTable() {
        assertTrue(Queries.chart(true, "b", "s", 0, 1, 1).sql().contains("FROM readings_1s"));
        assertTrue(Queries.chart(false, "b", "s", 0, 1, 1).sql().contains("FROM readings\n"));
    }
}
