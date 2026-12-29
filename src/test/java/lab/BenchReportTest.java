package lab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class BenchReportTest {
    private static BenchReport.Run run(String phase, String variant, int load, double p99, String problem) {
        return new BenchReport.Run(phase, variant, load, 0, 600, 1, p99, 5, 100, 0, 50, 0, 3, problem);
    }

    private final BenchReport report = new BenchReport(List.of(
            run("steps", "shared", 0, 10, ""), run("steps", "shared", 0, 20, ""), run("steps", "shared", 0, 30, ""),
            run("steps", "shared", 25, 400, ""), run("steps", "shared", 25, 9999, "load generator fell behind"),
            run("clients", "shared", 3, 50, ""), run("clients", "shared", 3, 70, "")));

    @Test
    void reportsMedianAndRangeOfValidRuns() {
        assertEquals(new BenchReport.Stat(20, 10, 30), report.stat("steps", "shared", 0, BenchReport.Run::quietP99));
        assertEquals(new BenchReport.Stat(60, 50, 70), report.stat("clients", "shared", 3, BenchReport.Run::quietP99));
        assertEquals(400, report.stat("steps", "shared", 25, BenchReport.Run::quietP99).max());
    }

    @Test
    void interferenceComparesNoisyWithAlone() {
        assertEquals(20, report.interference("shared", 25));
    }

    @Test
    void markdownCountsExcludedRuns() {
        String md = report.markdown(25, List.of(3));
        assertTrue(md.contains("| shared | 20 | 400 | 400-400 | 20.0x |"), md);
        assertTrue(md.contains("| 3 | 60 (50-70) | NaN"), md);
        assertTrue(md.contains("7 runs, 1 excluded"), md);
    }

    @Test
    void csvKeepsOneCellPerColumn() {
        String row = BenchReport.csv(run("steps", "fair", 25, 12.345, "a, b"));
        assertEquals(BenchReport.CSV_HEADER.split(",").length, row.split(",").length);
        assertTrue(row.startsWith("steps,fair,25,0,600,1.0,12.3,"), row);
    }
}
