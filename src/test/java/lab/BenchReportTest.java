package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class BenchReportTest {
    private static BenchReport.Run run(String phase, String variant, int load, double p99, String problem) {
        return new BenchReport.Run(phase, variant, load, 0, 1, p99, 5, 100, 0, 50, 0, problem);
    }

    private final BenchReport report = new BenchReport(List.of(
            run("steps", "shared", 0, 10, ""), run("steps", "shared", 0, 20, ""), run("steps", "shared", 0, 30, ""),
            run("steps", "shared", 50, 400, ""), run("steps", "shared", 50, 9999, "load generator fell behind"),
            run("sweep", "shared", 1, 50, ""), run("sweep", "shared", 5, 250, ""), run("sweep", "shared", 10, 150, "")));

    @Test
    void reportsMedianAndRangeOfValidRuns() {
        assertEquals(new BenchReport.Stat(20, 10, 30), report.stat("steps", "shared", 0, BenchReport.Run::victimP99));
        assertEquals(400, report.stat("steps", "shared", 50, BenchReport.Run::victimP99).max());
    }

    @Test
    void interferenceComparesNoisyWithAlone() {
        assertEquals(20, report.interference("shared", 50));
    }

    @Test
    void limitStopsAtTheFirstLoadThatMisses() {
        assertEquals(1, report.maxLoadWithin("shared", List.of(1, 5, 10), 200));
        assertEquals(0, report.maxLoadWithin("fair", List.of(1, 5), 200));
    }

    @Test
    void outputsCountExcludedRunsAndUseNullForMissingData() {
        String md = report.markdown(List.of("shared"), 50, List.of("shared"), List.of(1, 5, 10), 200);
        assertTrue(md.contains("| shared | 20 | 400 | 400-400 | 20.0x |"), md);
        assertTrue(md.contains("8 runs, 1 excluded"), md);
        String json = report.json(List.of("fair"), 50, List.of(), List.of(), 200, "my \"box\"");
        assertTrue(json.contains("\"interference\":null"), json);
        assertTrue(json.contains("\"machine\":\"my  box \""), json);
    }
}
