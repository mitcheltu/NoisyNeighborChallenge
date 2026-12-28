package lab;

import java.util.List;

/** One configuration under test. Each step in STEPS changes exactly one thing from the step before it. */
public record Variant(String name, boolean rollups, boolean perTenantIngest, boolean fairQueries, boolean dedicated) {
    public static final Variant SHARED = new Variant("shared", false, false, false, false);
    public static final Variant ROLLUPS = new Variant("rollups", true, false, false, false);
    public static final Variant INGEST = new Variant("ingest", true, true, false, false);
    public static final Variant FAIR = new Variant("fair", true, true, true, false);
    public static final Variant DEDICATED = new Variant("dedicated", true, true, true, true);

    public static final List<Variant> STEPS = List.of(SHARED, ROLLUPS, INGEST, FAIR, DEDICATED);

    public static Variant named(String name) {
        return STEPS.stream().filter(v -> v.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown variant: " + name));
    }
}
