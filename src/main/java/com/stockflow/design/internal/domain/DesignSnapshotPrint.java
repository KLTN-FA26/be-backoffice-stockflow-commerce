package com.stockflow.design.internal.domain;

/**
 * What an approved design is printed with, frozen into its snapshot (design-3d-print data design c12): the print
 * method and layout, the colours confirmed and the plates or screens they take, why a design over the colour limit was
 * approved anyway (null within it), and the effective print rule as it was at approval, as JSON.
 */
public record DesignSnapshotPrint(String methodCode, String layout, int colourCount, int plateCount,
                                  String overLimitReason, String rule) {
    public DesignSnapshotPrint {
        if (methodCode == null || layout == null || rule == null) {
            throw new IllegalArgumentException("A snapshot freezes its print method, layout and rule");
        }
        if (colourCount < 0 || colourCount > 12 || plateCount < Math.max(colourCount, 1)
                || plateCount > colourCount + 2) {
            throw new IllegalArgumentException("0 to 12 colours, and at least as many plates (at most two more)");
        }
    }

    /**
     * Approved at the colours counted at submission, one plate a colour (at least one). Task 2.4 lets the coordinator
     * confirm another count and approve over the limit with a reason.
     */
    public static DesignSnapshotPrint asCounted(String methodCode, String layout, int colours, String rule) {
        return new DesignSnapshotPrint(methodCode, layout, colours, Math.max(colours, 1), null, rule);
    }
}
