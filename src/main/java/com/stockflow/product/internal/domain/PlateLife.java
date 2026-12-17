package com.stockflow.product.internal.domain;

/**
 * How the plates of a print method live (quote rework 2026-12-15, KE-HOACH 3.11.2): kept to print again
 * ({@link PlateReuse#REUSABLE}), with up to two limits, or made again for every run ({@link PlateReuse#PER_RUN}).
 * Read whenever a plate set of the method is read, so a change applies to every set at once. Not a print rule: it is
 * not in the fingerprint, and changing it outdates no design.
 *
 * <p>States {@code ck_print_methods_plate_reuse} and {@code ck_print_methods_plate_limits} a second time (CLAUDE.md
 * §7).</p>
 *
 * @param reuse      REUSABLE or PER_RUN
 * @param idleMonths REUSABLE only: months a set is kept after its last production, 1-120; null = no limit
 * @param lifeUnits  REUSABLE only: pieces a set prints before it is worn out, at least 1; null = no limit
 */
public record PlateLife(PlateReuse reuse, Integer idleMonths, Long lifeUnits) {

    /** {@code ck_print_methods_plate_limits}: ten years is the longest a set is kept unused. */
    public static final int MAX_IDLE_MONTHS = 120;

    /** Kept until someone marks the set worn: what a new method states until the coordinator says otherwise. */
    public static final PlateLife KEPT_UNTIL_WORN = new PlateLife(PlateReuse.REUSABLE, null, null);

    public PlateLife {
        if (reuse == null) {
            throw PrintRules.invalid("plateReuse", "NotNull", "Choose whether the method's plates are kept");
        }
        if (idleMonths != null && (idleMonths < 1 || idleMonths > MAX_IDLE_MONTHS)) {
            throw PrintRules.invalid("plateIdleMonths", "Range", "Plates are kept 1 to 120 months");
        }
        if (lifeUnits != null && lifeUnits < 1) {
            throw PrintRules.invalid("plateLifeUnits", "Range", "A plate set prints at least 1 piece");
        }
        if (reuse == PlateReuse.PER_RUN && idleMonths != null) {
            throw PrintRules.invalid("plateIdleMonths", "PerRun", "Plates made for every run are not kept");
        }
        if (reuse == PlateReuse.PER_RUN && lifeUnits != null) {
            throw PrintRules.invalid("plateLifeUnits", "PerRun", "Plates made for every run are not kept");
        }
    }
}
