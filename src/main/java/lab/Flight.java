package lab;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/** One recorded flight held in memory, replayed in a loop. Rows must be sorted by time offset. */
public final class Flight {
    /** Pause between loops so the last reading of one loop and the first of the next never share a timestamp. */
    private static final long LOOP_GAP_US = 5_000;

    private final String[] series;
    private final long[] offsetUs;
    private final String[] value;
    private final long loopUs;

    private Flight(String[] series, long[] offsetUs, String[] value) {
        this.series = series;
        this.offsetUs = offsetUs;
        this.value = value;
        this.loopUs = offsetUs[offsetUs.length - 1] + LOOP_GAP_US;
    }

    /** Reads a gzipped CSV with a header line and the columns series,offset_us,value. */
    public static Flight load(Path csvGz) throws IOException {
        List<String> series = new ArrayList<>();
        List<Long> offsets = new ArrayList<>();
        List<String> values = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(csvGz)), StandardCharsets.UTF_8))) {
            in.readLine();
            for (String line; (line = in.readLine()) != null; ) {
                String[] cells = line.split(",");
                long offset = Long.parseLong(cells[1]);
                if (!offsets.isEmpty() && offset < offsets.get(offsets.size() - 1)) {
                    throw new IOException(csvGz + " is not sorted by offset_us");
                }
                series.add(cells[0].intern());
                offsets.add(offset);
                values.add(cells[2]);
            }
        }
        if (offsets.isEmpty()) throw new IOException(csvGz + " has no rows");
        return new Flight(series.toArray(String[]::new), offsets.stream().mapToLong(Long::longValue).toArray(),
                values.toArray(String[]::new));
    }

    public int rowsPerLoop() { return offsetUs.length; }

    public long loopUs() { return loopUs; }

    /**
     * Appends every reading from replay time fromUs (inclusive) to toUs (exclusive) as rows for the readings table.
     * A reading's timestamp is epochUs plus its replay time. Returns the number of rows appended.
     */
    public int appendTsv(StringBuilder out, String tenant, String origin, String vehicle,
                         long epochUs, long fromUs, long toUs) {
        int rows = 0;
        long loop = fromUs / loopUs;
        int i = firstAtOrAfter(fromUs - loop * loopUs);
        while (true) {
            if (i == offsetUs.length) {
                i = 0;
                loop++;
            }
            long t = loop * loopUs + offsetUs[i];
            if (t >= toUs) return rows;
            out.append(tenant).append('\t').append(origin).append('\t').append(vehicle).append('/').append(series[i])
                    .append('\t').append(epochUs + t).append('\t').append(value[i]).append('\n');
            rows++;
            i++;
        }
    }

    private int firstAtOrAfter(long offset) {
        int lo = 0;
        int hi = offsetUs.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (offsetUs[mid] < offset) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }
}
