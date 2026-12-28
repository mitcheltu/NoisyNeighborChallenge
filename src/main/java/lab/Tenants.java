package lab;

import java.util.List;

/** The simulated customers. A is the noisy one. */
public final class Tenants {
    public static final String NOISY = "a";
    public static final List<String> VICTIMS = List.of("b", "c");
    public static final List<String> ALL = List.of("a", "b", "c");

    private Tenants() {}
}
