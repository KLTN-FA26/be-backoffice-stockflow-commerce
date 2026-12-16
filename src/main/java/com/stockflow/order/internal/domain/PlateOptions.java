package com.stockflow.order.internal.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the Production Coordinator may choose for a design's plates at its approval (KE-HOACH 3.11.4; LUONG-NGHIEP-VU
 * 4.1), and why each other choice is not offered. Pure: the caller reads the method and the parent SKU's set.
 *
 * <ul>
 *   <li>A method whose plates are made for every run: {@link PlateChoice#PER_RUN} only.</li>
 *   <li>Otherwise {@link PlateChoice#NEW} always; {@link PlateChoice#REUSE_PARENT} for a revision whose parent SKU's
 *       set is kept, not retired and not expired; {@link PlateChoice#PARTIAL} for a revision whose parent SKU's kept
 *       set is in use and not expired - a set not made yet is chosen anew instead (SOAT-THIET-KE: the new SKU never
 *       holds two sets not made).</li>
 *   <li>A parent set that is itself PARTIAL prints with its base's plates: while that base is retired it prints
 *       nothing, so neither is offered (owner decision D3: the parent's own way out is a remake of the base or a full
 *       set of its own).</li>
 * </ul>
 *
 * @param refused each choice not offered, with its reason code ({@code PER_RUN_METHOD}, {@code KEPT_METHOD},
 *                {@code NOT_A_REVISION}, {@code PARENT_HAS_NO_SET}, {@code PARENT_SET_PER_RUN},
 *                {@code PARENT_SET_RETIRED}, {@code PARENT_SET_BASE_RETIRED}, {@code PARENT_SET_EXPIRED},
 *                {@code PARENT_SET_NOT_MADE})
 */
public record PlateOptions(List<PlateChoice> allowed, Map<PlateChoice, String> refused) {

    public PlateOptions {
        allowed = List.copyOf(allowed);
        refused = Collections.unmodifiableMap(new LinkedHashMap<>(refused));
    }

    /**
     * The parent SKU's set as the decision reads it: the set, whether it expired today, and - for a set built on a
     * base - whether a base it prints with is retired or expired (SOAT-CODE-9 #8: either way it cannot print).
     */
    public record ParentSet(PlateSet set, boolean expired, boolean baseRetired) {

        public ParentSet(PlateSet set, boolean expired) {
            this(set, expired, false);
        }
    }

    /**
     * @param perRun   the design's method makes its plates for every run
     * @param revision the design revises an approved one
     * @param parent   the parent SKU's set the choices build on (its most recently used set in use, else the one not
     *                 made); null when it has none, or for a design that revises nothing
     */
    public static PlateOptions of(boolean perRun, boolean revision, ParentSet parent) {
        List<PlateChoice> allowed = new ArrayList<>();
        Map<PlateChoice, String> refused = new LinkedHashMap<>();
        if (perRun) {
            allowed.add(PlateChoice.PER_RUN);
            refused.put(PlateChoice.NEW, "PER_RUN_METHOD");
            refused.put(PlateChoice.REUSE_PARENT, "PER_RUN_METHOD");
            refused.put(PlateChoice.PARTIAL, "PER_RUN_METHOD");
            return new PlateOptions(allowed, refused);
        }
        allowed.add(PlateChoice.NEW);
        String parentReason = parentReason(revision, parent);
        if (parentReason == null) {
            allowed.add(PlateChoice.REUSE_PARENT);
        } else {
            refused.put(PlateChoice.REUSE_PARENT, parentReason);
        }
        if (parentReason == null && parent.set().status() == PlateSetStatus.IN_USE) {
            allowed.add(PlateChoice.PARTIAL);
        } else {
            refused.put(PlateChoice.PARTIAL, parentReason == null ? "PARENT_SET_NOT_MADE" : parentReason);
        }
        refused.put(PlateChoice.PER_RUN, "KEPT_METHOD");
        return new PlateOptions(allowed, refused);
    }

    public boolean allows(PlateChoice choice) {
        return allowed.contains(choice);
    }

    private static String parentReason(boolean revision, ParentSet parent) {
        if (!revision) {
            return "NOT_A_REVISION";
        }
        if (parent == null) {
            return "PARENT_HAS_NO_SET";
        }
        if (parent.set().perRun()) {
            return "PARENT_SET_PER_RUN";
        }
        if (parent.set().status() == PlateSetStatus.RETIRED) {
            return "PARENT_SET_RETIRED";
        }
        if (parent.baseRetired()) {
            return "PARENT_SET_BASE_RETIRED";
        }
        if (parent.expired()) {
            return "PARENT_SET_EXPIRED";
        }
        return null;
    }
}
