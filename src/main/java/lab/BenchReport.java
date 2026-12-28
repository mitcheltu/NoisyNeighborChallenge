package lab;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToDoubleFunction;

/** Turns raw benchmark runs into medians, ranges and the two headline results. */
public final class BenchReport {
    /** victimP99 is the worse of the two quiet tenants. problem is empty when the run is trustworthy. */
    public record Run(String phase, String variant, int load, int repeat, double victimP50, double victimP99,
                      double victimDelayP99, double victimReadRows, long victimFailures, double noisyP99,
                      long noisyRejectedRows, String problem) {}

    public record Stat(double median, double min, double max) {}

    private final List<Run> runs;

    public BenchReport(List<Run> runs) { this.runs = List.copyOf(runs); }

    private List<Run> valid(String phase, String variant, int load) {
        return runs.stream().filter(r -> r.phase().equals(phase) && r.variant().equals(variant) && r.load() == load
                && r.problem().isEmpty()).toList();
    }

    public Stat stat(String phase, String variant, int load, ToDoubleFunction<Run> metric) {
        double[] v = valid(phase, variant, load).stream().mapToDouble(metric).sorted().toArray();
        if (v.length == 0) return new Stat(Double.NaN, Double.NaN, Double.NaN);
        double median = v.length % 2 == 1 ? v[v.length / 2] : (v[v.length / 2 - 1] + v[v.length / 2]) / 2;
        return new Stat(median, v[0], v[v.length - 1]);
    }

    /** Quiet tenants' p99 while A is noisy, divided by their p99 alone in the same variant. 1.0 is perfect isolation. */
    public double interference(String variant, int load) {
        return stat("steps", variant, load, Run::victimP99).median() / stat("steps", variant, 0, Run::victimP99).median();
    }

    /** Highest tested load up to which every load kept the median victim p99 within target; 0 if none did. */
    public int maxLoadWithin(String variant, List<Integer> loads, double targetMillis) {
        int best = 0;
        for (int load : loads.stream().sorted().toList()) {
            if (!(stat("sweep", variant, load, Run::victimP99).median() <= targetMillis)) break;
            best = load;
        }
        return best;
    }

    public String markdown(List<String> steps, int noisyLoad, List<String> modes, List<Integer> loads, double target) {
        StringBuilder out = new StringBuilder("| Step | B/C p99 alone (ms) | B/C p99, A noisy (ms) | Range (ms) "
                + "| Interference | Data delay p99 (ms) | Rows read per query | A p99 (ms) | A rows rejected |\n"
                + "|---|---|---|---|---|---|---|---|---|\n");
        for (String v : steps) {
            Stat noisy = stat("steps", v, noisyLoad, Run::victimP99);
            out.append(String.format(Locale.ROOT, "| %s | %.0f | %.0f | %.0f-%.0f | %.1fx | %.0f | %.0f | %.0f | %.0f |%n", v,
                    stat("steps", v, 0, Run::victimP99).median(), noisy.median(), noisy.min(), noisy.max(),
                    interference(v, noisyLoad), stat("steps", v, noisyLoad, Run::victimDelayP99).median(),
                    stat("steps", v, noisyLoad, Run::victimReadRows).median(),
                    stat("steps", v, noisyLoad, Run::noisyP99).median(),
                    stat("steps", v, noisyLoad, Run::noisyRejectedRows).median()));
        }
        for (String mode : modes) {
            out.append(String.format(Locale.ROOT, "%n%s: highest tested load with B/C p99 within %.0f ms: %dx", mode, target,
                    maxLoadWithin(mode, loads, target)));
        }
        long bad = runs.stream().filter(r -> !r.problem().isEmpty()).count();
        return out.append(String.format("%n%n%d runs, %d excluded as invalid.%n", runs.size(), bad))
                .toString().replace("\r\n", "\n");
    }

    /** JSON for the results page. NaN becomes null. */
    public String json(List<String> steps, int noisyLoad, List<String> modes, List<Integer> loads, double target,
                       String machine) {
        List<String> stepRows = new ArrayList<>();
        for (String v : steps) {
            stepRows.add("{\"variant\":\"" + v + "\",\"alone\":" + json(stat("steps", v, 0, Run::victimP99))
                    + ",\"noisy\":" + json(stat("steps", v, noisyLoad, Run::victimP99))
                    + ",\"interference\":" + num(interference(v, noisyLoad))
                    + ",\"delay\":" + json(stat("steps", v, noisyLoad, Run::victimDelayP99))
                    + ",\"readRows\":" + json(stat("steps", v, noisyLoad, Run::victimReadRows))
                    + ",\"noisyP99\":" + json(stat("steps", v, noisyLoad, Run::noisyP99)) + "}");
        }
        List<String> sweepRows = new ArrayList<>();
        for (String m : modes) {
            for (int load : loads) {
                sweepRows.add("{\"variant\":\"" + m + "\",\"load\":" + load + ",\"p99\":"
                        + json(stat("sweep", m, load, Run::victimP99)) + "}");
            }
        }
        List<String> limits = new ArrayList<>();
        for (String m : modes) limits.add("\"" + m + "\":" + maxLoadWithin(m, loads, target));
        long bad = runs.stream().filter(r -> !r.problem().isEmpty()).count();
        return "{\"machine\":\"" + machine.replaceAll("[\"\\\\\\p{Cntrl}]", " ") + "\",\"noisyLoad\":" + noisyLoad
                + ",\"targetMs\":" + num(target) + ",\"runs\":" + runs.size() + ",\"invalid\":" + bad
                + ",\"steps\":[" + String.join(",", stepRows) + "],\"sweep\":[" + String.join(",", sweepRows)
                + "],\"maxLoad\":{" + String.join(",", limits) + "}}\n";
    }

    private static String json(Stat s) {
        return "{\"median\":" + num(s.median()) + ",\"min\":" + num(s.min()) + ",\"max\":" + num(s.max()) + "}";
    }

    private static String num(double d) {
        return Double.isFinite(d) ? String.format(Locale.ROOT, "%.2f", d) : "null";
    }
}
