package com.stockflow.identity.api;

import java.util.List;
import java.util.UUID;

/**
 * What a module keeping its own record about a staff account (fulfillment's driver profile, kltn-docs 09 BR-48) needs to
 * show it and check it still fits: the sign-in name, the full name, whether the account is ACTIVE and the warehouses
 * the System Admin assigned it to. No e-mail, phone or the reason an account was locked: user management
 * shows those, under its own permission.
 *
 * @param fullName     as typed, null when none was given (show the username then)
 * @param active       the account's status is ACTIVE; false for a LOCKED or DISABLED one
 * @param warehouseIds the warehouses assigned in {@code identity.user_warehouse}
 */
public record StaffAccount(UUID userId, String username, String fullName, boolean active,
                           List<UUID> warehouseIds) {

    public StaffAccount {
        warehouseIds = warehouseIds == null ? List.of() : List.copyOf(warehouseIds);
    }

    /** Full name, or the username when none was given. */
    public String displayName() {
        return fullName == null || fullName.isBlank() ? username : fullName;
    }
}
