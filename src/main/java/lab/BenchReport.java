package lab;

import java.util.List;
import java.util.Locale;
import java.util.function.ToDoubleFunction;

/** Turns raw benchmark runs into medians and ranges. */
public final class BenchReport {
    /** quiet* covers all queries of every customer except A. problem is empty when the run is trustworthy. */
    public record Run(String phase, String variant, int load, int repeat, int quietQueries, double quietP50, double quietP99,
                      double quietDelayP99, double quietReadRows, long quietFailures, double noisyP99,
                      long noisyRejectedRows, double generatorLagP99, String problem) {}

    public record Stat(double median, double min, double max) {}

    static final String CSV_HEADER = "phase,variant,load,repeat,quiet_queries,quiet_p50_ms,quiet_p99_ms,quiet_data_delay_p99_ms,"
            + "quiet_rows_read_per_query,quiet_failed_queries,a_p99_ms,a_rejected_rows,generator_lag_p99_ms,problem\n";

    private final List<Run> runs;

    public BenchReport(List<Run> runs) { this.runs = List.copyOf(runs); }

    static String csv(Run r) {
        return String.format(Locale.ROOT, "%s,%s,%d,%d,%d,%.1f,%.1f,%.1f,%.0f,%d,%.1f,%d,%.1f,%s\n", r.phase(), r.variant(), r.load(),
                r.repeat(), r.quietQueries(), r.quietP50(), r.quietP99(), r.quietDelayP99(), r.quietReadRows(),
                r.quietFailures(), r.noisyP99(), r.noisyRejectedRows(), r.generatorLagP99(), r.problem().replace(',', ';'));
    }

    public Stat stat(String phase, String variant, int load, ToDoubleFunction<Run> metric) {
        double[] v = runs.stream().filter(r -> r.phase().equals(phase) && r.variant().equals(variant) && r.load() == load
                && r.problem().isEmpty()).mapToDouble(metric).sorted().toArray();
        if (v.length == 0) return new Stat(Double.NaN, Double.NaN, Double.NaN);
        double median = v.length % 2 == 1 ? v[v.length / 2] : (v[v.length / 2 - 1] + v[v.length / 2]) / 2;
        return new Stat(median, v[0], v[v.length - 1]);
    }

    /** Quiet customers' p99 while A is noisy, divided by their p99 alone in the same variant. 1.0 is perfect isolation. */
    public double interference(String variant, int load) {
        return stat("steps", variant, load, Run::quietP99).median() / stat("steps", variant, 0, Run::quietP99).median();
    }

    public String markdown(int noisyLoad, List<Integer> clientCounts) {
        StringBuilder out = new StringBuilder("| Step | p99 alone (ms) | p99, A noisy (ms) | Range | Interference | Rows per query | A p99 (ms) |\n"
                + "|---|---|---|---|---|---|---|\n");
        for (Variant step : Variant.STEPS) {
            String v = step.name();
            Stat noisy = stat("steps", v, noisyLoad, Run::quietP99);
            out.append(String.format(Locale.ROOT, "| %s | %.0f | %.0f | %.0f-%.0f | %.1fx | %.0f | %.0f |\n", v,
                    stat("steps", v, 0, Run::quietP99).median(), noisy.median(), noisy.min(), noisy.max(), interference(v, noisyLoad),
                    stat("steps", v, noisyLoad, Run::quietReadRows).median(), stat("steps", v, noisyLoad, Run::noisyP99).median()));
        }
        out.append("\n| Customers | shared p99 (ms) | fair p99 (ms) |\n|---|---|---|\n");
        for (int n : clientCounts) {
            Stat s = stat("clients", "shared", n, Run::quietP99);
            Stat f = stat("clients", "fair", n, Run::quietP99);
            out.append(String.format(Locale.ROOT, "| %d | %.0f (%.0f-%.0f) | %.0f (%.0f-%.0f) |\n", n, s.median(), s.min(), s.max(),
                    f.median(), f.min(), f.max()));
        }
        long bad = runs.stream().filter(r -> !r.problem().isEmpty()).count();
        return out.append(String.format("\n%d runs, %d excluded as invalid.\n", runs.size(), bad)).toString();
    }
}
