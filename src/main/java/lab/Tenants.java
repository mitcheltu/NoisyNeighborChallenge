package lab;

import java.util.List;
import java.util.stream.IntStream;

/**
 * The simulated customers. A is the noisy one. K01, K02, ... are ordinary customers added one after another.
 * N01 is a customer that starts in its own separate database.
 */
public final class Tenants {
    public static final String NOISY = "a";
    public static final List<String> VICTIMS = List.of("b", "c");
    public static final List<String> ALL = List.of("a", "b", "c");
    public static final String NEWCOMER = "n01";
    public static final int MAX_CLIENTS = 24;

    private Tenants() {}

    public static List<String> clients(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(i -> String.format("k%02d", i)).toList();
    }

    public static boolean known(String tenant) {
        return ALL.contains(tenant) || clients(MAX_CLIENTS).contains(tenant);
    }

    /** Which recorded flight a customer replays. */
    public static String flightOf(String tenant) {
        if (ALL.contains(tenant)) return tenant;
        if (tenant.equals(NEWCOMER)) return "c";
        return Integer.parseInt(tenant.substring(1)) % 2 == 1 ? "b" : "c";
    }
}
