package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class SamplesTest {
    @Test
    void usesNearestRankPercentiles() {
        Samples s = new Samples();
        for (int i = 100; i >= 1; i--) s.add(i);
        assertEquals(new Samples.Summary(100, 50, 99, 100), s.summary());
    }

    @Test
    void growsPastInitialCapacity() {
        Samples s = new Samples();
        for (int i = 0; i < 5000; i++) s.add(1);
        assertEquals(5000, s.summary().count());
    }

    @Test
    void recentIgnoresOldSamples() throws Exception {
        Samples s = new Samples();
        s.add(999);
        Thread.sleep(150);
        s.add(5);
        assertEquals(new Samples.Summary(1, 5, 5, 5), s.recent(100));
    }

    @Test
    void emptyIsZero() {
        assertEquals(new Samples.Summary(0, 0, 0, 0), new Samples().summary());
    }
}
