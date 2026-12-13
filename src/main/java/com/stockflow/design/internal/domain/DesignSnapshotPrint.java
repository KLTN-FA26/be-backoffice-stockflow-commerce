package com.stockflow.design.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.util.List;
import java.util.Map;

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

    /** The longest reason a design over its colour limit is approved with ({@code design_snapshot.over_limit_reason}). */
    public static final int REASON_MAX = 500;

    /**
     * Approved at the colours counted at submission, one plate a colour (at least one): what a test or a backfill freezes
     * when nobody confirmed anything.
     */
    public static DesignSnapshotPrint asCounted(String methodCode, String layout, int colours, String rule) {
        return new DesignSnapshotPrint(methodCode, layout, colours, Math.max(colours, 1), null, rule);
    }

    /**
     * What the coordinator confirms at approval (design-3d-print plan §4.3, §10.1 V6), checked here as
     * {@code ck_design_snapshot_colours} and {@code ck_design_snapshot_over_limit} check it again:
     *
     * <ul>
     *   <li>the colours: the machine's count unless the coordinator types another, never fewer - the machine counted the
     *       inks the layout lists for sure, a person can only find more (an image it was unsure of) - and at most 12;</li>
     *   <li>the plates: those colours plus the plates the method's white rules add without counting them as colours
     *       ({@code extraPlates}: white ink and the underbase when white does not count), unless typed; at least one and
     *       at least the colours, at most two more;</li>
     *   <li>over the rule's limit: refused under a {@code BLOCK} policy (the customer reduces the colours), approved
     *       under {@code REVIEW} only with a reason, kept with the snapshot; a reason given within the limit is refused,
     *       so a snapshot's reason always means "approved over".</li>
     * </ul>
     *
     * @param confirmedColours the colours the coordinator typed, or null for the machine's
     * @param confirmedPlates  the plates the coordinator typed, or null for the derived count
     * @throws BusinessException 400 {@code VALIDATION_FAILED} on {@code colourCount}, {@code plateCount} or
     *         {@code overLimitReason}; 409 {@code DESIGN_COLOUR_COUNT_EXCEEDED} over the limit of a {@code BLOCK} rule
     */
    public static DesignSnapshotPrint confirmed(String methodCode, String layout, int machineColours,
                                                Integer confirmedColours, Integer confirmedPlates, int extraPlates,
                                                String overLimitReason, int maxColours, String overLimitPolicy,
                                                String rule) {
        int colours = confirmedColours == null ? machineColours : confirmedColours;
        if (colours < machineColours || colours > 12) {
            throw invalid("colourCount", "The colours confirmed are from the " + machineColours
                    + " the machine counted to 12", "Range");
        }
        int plates;
        if (confirmedPlates == null) {
            plates = Math.min(Math.max(colours + Math.max(extraPlates, 0), Math.max(colours, 1)), colours + 2);
        } else {
            plates = confirmedPlates;
            if (plates < Math.max(colours, 1) || plates > colours + 2) {
                throw invalid("plateCount", "The plates are at least the colours (and one), at most two more",
                        "Range");
            }
        }
        String reason = overLimitReason == null || overLimitReason.isBlank() ? null : overLimitReason.strip();
        boolean over = colours > maxColours;
        if (over && !"REVIEW".equals(overLimitPolicy)) {
            throw new BusinessException(ErrorCode.DESIGN_COLOUR_COUNT_EXCEEDED, colours
                    + " colours; the print method allows " + maxColours, List.of(),
                    Map.of("colourCount", colours, "maxColours", maxColours), "refusal.design.colourCountExceeded",
                    maxColours);
        }
        if (over && reason == null) {
            throw invalid("overLimitReason", "Say why a design over the print method's " + maxColours
                    + " colours is approved", "NotBlank");
        }
        if (!over && reason != null) {
            throw invalid("overLimitReason", "A reason is given only for a design over the colour limit", "Null");
        }
        if (reason != null && reason.length() > REASON_MAX) {
            throw invalid("overLimitReason", "The reason is at most " + REASON_MAX + " characters", "Size");
        }
        return new DesignSnapshotPrint(methodCode, layout, colours, plates, reason, rule);
    }

    /**
     * {@link #confirmed} held to the limit the design was submitted under ({@code PrintColours}): on a black-only
     * template one colour, and over it nothing is approved whatever the method's policy - the submission refused such
     * a design, so a REVIEW method must not let the coordinator approve it with a reason either (plan §10.1 V12).
     *
     * @param blackOnly whether the template prints black only
     */
    @SuppressWarnings("java:S107")
    public static DesignSnapshotPrint confirmedOn(boolean blackOnly, String methodCode, String layout,
                                                  int machineColours, Integer confirmedColours,
                                                  Integer confirmedPlates, int extraPlates, String overLimitReason,
                                                  int maxColours, String overLimitPolicy, String rule) {
        return confirmed(methodCode, layout, machineColours, confirmedColours, confirmedPlates, extraPlates,
                overLimitReason, blackOnly ? Math.min(1, maxColours) : maxColours,
                blackOnly ? "BLOCK" : overLimitPolicy, rule);
    }

    private static BusinessException invalid(String field, String message, String code) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message, List.of(new FieldError(field, message,
                code)));
    }
}
