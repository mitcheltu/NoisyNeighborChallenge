package lab;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Customer N01's own channel names and units, and how they map to the central ones. Adding a customer with another
 * format means adding a map like this one, not changing the central schema.
 */
public final class ClientFormat {
    /** central value = customer value * factor */
    record Channel(String theirs, double factor) {}

    static final Map<String, Channel> CHANNELS = new LinkedHashMap<>();

    static {
        CHANNELS.put("accel_x", new Channel("IMU_AX_G", 9.80665));
        CHANNELS.put("accel_y", new Channel("IMU_AY_G", 9.80665));
        CHANNELS.put("accel_z", new Channel("IMU_AZ_G", 9.80665));
        CHANNELS.put("altitude_m", new Channel("ALT_FT", 0.3048));
        CHANNELS.put("battery_v", new Channel("VBAT_MV", 0.001));
        for (int i = 1; i <= 4; i++) CHANNELS.put("motor_" + i, new Channel("MOT" + i + "_PCT", 0.01));
    }

    private static final Map<String, String> CENTRAL_NAMES =
            CHANNELS.entrySet().stream().collect(Collectors.toMap(e -> e.getValue().theirs(), Map.Entry::getKey));

    private ClientFormat() {}

    static Channel of(String centralSeries) {
        Channel c = CHANNELS.get(centralSeries.substring(centralSeries.indexOf('/') + 1));
        if (c == null) throw new IllegalArgumentException("unknown series");
        return c;
    }

    /** "v000/battery_v" becomes "v000/VBAT_MV". */
    static String theirName(String centralSeries) {
        return centralSeries.substring(0, centralSeries.indexOf('/') + 1) + of(centralSeries).theirs();
    }

    /** Central rows (tenant, origin, series, ts, value) to the customer's rows (channel, ts, reading). */
    public static String toTheirs(CharSequence centralTsv) {
        StringBuilder out = new StringBuilder(centralTsv.length());
        centralTsv.toString().lines().forEach(line -> {
            String[] c = line.split("\t");
            out.append(theirName(c[2])).append('\t').append(c[3]).append('\t')
                    .append(Double.parseDouble(c[4]) / of(c[2]).factor()).append('\n');
        });
        return out.toString();
    }

    /** The customer's rows to central rows, keeping only readings taken at or after fromUs. */
    public static String toCentral(String tenant, String theirTsv, long fromUs) {
        StringBuilder out = new StringBuilder(theirTsv.length() * 2);
        theirTsv.lines().forEach(line -> {
            String[] c = line.split("\t");
            if (Long.parseLong(c[1]) < fromUs) return;
            int slash = c[0].indexOf('/');
            String central = CENTRAL_NAMES.get(c[0].substring(slash + 1));
            if (central == null) throw new IllegalArgumentException("unmapped channel " + c[0]);
            out.append(tenant).append("\tlive\t").append(c[0], 0, slash + 1).append(central).append('\t').append(c[1])
                    .append('\t').append(Double.parseDouble(c[2]) * CHANNELS.get(central).factor()).append('\n');
        });
        return out.toString();
    }

    /** SQL for the central series name and value of a row in the customer's table. The same map as toCentral. */
    static String sqlSeries() { return rename("channel", theirs(), ours()); }

    static String sqlValue() { return "reading * transform(" + part("channel", 2) + ", " + theirs() + ", " + factors() + ", nan)"; }

    /** The reverse, used once to create the customer's history. */
    static String sqlTheirName() { return rename("series", ours(), theirs()); }

    static String sqlTheirValue() { return "value / transform(" + part("series", 2) + ", " + ours() + ", " + factors() + ", nan)"; }

    private static String rename(String column, String from, String to) {
        return "concat(" + part(column, 1) + ", '/', transform(" + part(column, 2) + ", " + from + ", " + to + ", ''))";
    }

    private static String part(String column, int n) { return "splitByChar('/', toString(" + column + "))[" + n + "]"; }

    private static String ours() { return list(CHANNELS.keySet().stream().map(s -> "'" + s + "'")); }

    private static String theirs() { return list(CHANNELS.values().stream().map(c -> "'" + c.theirs() + "'")); }

    private static String factors() { return list(CHANNELS.values().stream().map(c -> "toFloat64('" + c.factor() + "')")); }

    private static String list(Stream<String> items) { return items.collect(Collectors.joining(", ", "[", "]")); }
}
