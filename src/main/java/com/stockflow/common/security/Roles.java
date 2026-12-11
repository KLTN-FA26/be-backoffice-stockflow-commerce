package com.stockflow.common.security;

/**
 * String constants for the roles.
 *
 * <p>This class exists ONLY because Java annotation arguments must be compile-time constants:
 * {@code @PreAuthorize("hasAnyAuthority('" + Roles.WAREHOUSE_STAFF + "')")} compiles,
 * {@code Role.WAREHOUSE_STAFF.name()} does not. Everywhere else, prefer the {@link Role} enum.</p>
 */
public final class Roles {

    public static final String WAREHOUSE_STAFF     = "WAREHOUSE_STAFF";
    public static final String WAREHOUSE_MANAGER   = "WAREHOUSE_MANAGER";
    public static final String CUSTOMER            = "CUSTOMER";
    public static final String SALES_STAFF         = "SALES_STAFF";
    /** Was ECOMMERCE_ADMIN until V20261107000100 renamed it (kltn-docs 00 §2, 2026-11-05). Same id, same grants. */
    public static final String SALES_MANAGER       = "SALES_MANAGER";
    /** Added by V20261108002600 (kltn-docs 00 §2.1, decision 2026-11-07). */
    public static final String PRODUCTION_COORDINATOR = "PRODUCTION_COORDINATOR";
    public static final String ACCOUNTANT          = "ACCOUNTANT";
    /** Added by V20270328000100 (kltn-docs 09 BR-48, 11/12/2026). No permission yet. */
    public static final String DRIVER              = "DRIVER";
    public static final String SYSTEM_ADMIN        = "SYSTEM_ADMIN";

    private Roles() {
    }
}
