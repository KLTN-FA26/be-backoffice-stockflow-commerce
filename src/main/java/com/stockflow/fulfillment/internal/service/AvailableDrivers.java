package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.entity.DriverProfileJpaEntity;
import com.stockflow.fulfillment.internal.repository.DriverProfileJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffAccount;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The drivers a load of a warehouse may be given (kltn-docs 09 BR-48, BR-49; owner decision 11/12/2026, q5): ACTIVE
 * profiles of that warehouse whose account is still ACTIVE and still assigned to it - a profile "Lệch kho" is not
 * given a load. Ready for the assignment of vehicles and drivers (delivery round P2), which will also leave out the
 * drivers already on a load not yet back.
 */
@Component
public class AvailableDrivers {

    private final DriverProfileJpaRepository profiles;
    private final IdentityService identity;

    AvailableDrivers(DriverProfileJpaRepository profiles, IdentityService identity) {
        this.profiles = profiles;
        this.identity = identity;
    }

    /** The accounts of the drivers available at {@code warehouseId}. */
    public List<UUID> at(UUID warehouseId) {
        List<DriverProfileJpaEntity> active = profiles.findByWarehouseIdAndStatus(warehouseId, Drivers.ACTIVE);
        if (active.isEmpty()) {
            return List.of();
        }
        Map<UUID, StaffAccount> accounts = identity.staffAccounts(
                active.stream().map(DriverProfileJpaEntity::getUserId).toList());
        return active.stream().map(DriverProfileJpaEntity::getUserId).filter(userId -> {
            StaffAccount account = accounts.get(userId);
            return account != null && account.active() && account.warehouseIds().contains(warehouseId);
        }).toList();
    }
}
