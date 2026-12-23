package com.stockflow.product.api;

import java.util.UUID;

/**
 * A print method as another module names it: a layout document and a frozen snapshot carry its code, and a design
 * whose method went INACTIVE must choose again (design-3d-print plan §3.4).
 *
 * @param status       {@code ACTIVE} or {@code INACTIVE}
 * @param customerNote     the short note shown to the customer, or null
 * @param minOrderQuantity the method's default minimum order quantity in pieces, or null when not declared; shown,
 *                         never priced or enforced. A warehouse may state its own (order module)
 * @param leadTimeDays     the method's default lead time in working days, or null when not declared; shown only
 * @param plateReuse       {@code REUSABLE} (a plate set is kept to print again) or {@code PER_RUN} (made for every run,
 *                         never expires); the order module's plate sets read it
 * @param plateIdleMonths  REUSABLE only: months a set is kept after its last production; null = no limit
 * @param plateLifeUnits   REUSABLE only: pieces a set prints before it is worn out; null = no limit
 */
public record PrintMethodSummary(UUID id, String code, String name, String status, String customerNote,
                                 int sortOrder, Integer minOrderQuantity, Integer leadTimeDays, String plateReuse,
                                 Integer plateIdleMonths, Long plateLifeUnits) {

    /** {@link #plateReuse} of a method whose plates are kept to print again. */
    public static final String REUSABLE = "REUSABLE";

    /** {@link #plateReuse} of a method whose plates are made for every run. */
    public static final String PER_RUN = "PER_RUN";

    /** A method that declares neither figure and keeps its plates until they are marked worn. */
    public PrintMethodSummary(UUID id, String code, String name, String status, String customerNote, int sortOrder) {
        this(id, code, name, status, customerNote, sortOrder, null, null, REUSABLE, null, null);
    }

    /** Whether a plate set of the method is made for every run. */
    public boolean platesPerRun() {
        return PER_RUN.equals(plateReuse);
    }

    public boolean active() {
        return "ACTIVE".equals(status);
    }
}
