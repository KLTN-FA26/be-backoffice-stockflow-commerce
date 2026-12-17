package com.stockflow.order.internal.domain;

/**
 * How long a print method's plates last (KE-HOACH 3.11.2), as the plate sets read it from {@code product :: api}
 * when they are read: a change of the method's setting applies to every set of the method at once.
 *
 * @param perRun     plates made for every run: the set never expires
 * @param idleMonths months a kept set lasts after its last production; null = no limit
 * @param lifeUnits  pieces a kept set prints before it is worn out; null = no limit
 */
public record PlateLimits(boolean perRun, Integer idleMonths, Long lifeUnits) {

    /** Kept until marked worn: what a set reads when its method is gone from the configuration. */
    public static final PlateLimits UNLIMITED = new PlateLimits(false, null, null);

    public PlateLimits {
        if (perRun && (idleMonths != null || lifeUnits != null)) {
            throw new IllegalArgumentException("Plates made for every run have no limit");
        }
    }
}
