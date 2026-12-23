package com.stockflow.order.internal.service;

import com.stockflow.design.spi.PlateSets;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * The order module's answer to {@link PlateSets}: the design approval's plate choice, written by
 * {@link PlateSetService} in the approval's transaction (KE-HOACH 3.11.3).
 */
@Component
class PlateSetsAdapter implements PlateSets {

    private final PlateSetService plateSets;

    PlateSetsAdapter(PlateSetService plateSets) {
        this.plateSets = plateSets;
    }

    @Override
    public Options optionsFor(String methodCode, UUID parentSnapshotId, UUID sourceVariantId) {
        return plateSets.optionsFor(methodCode, parentSnapshotId, sourceVariantId);
    }

    @Override
    public UUID record(RecordPlates command) {
        // The parent SKU's cost sheet is no longer copied (THIET-KE-BE D17): a cost is entered on a pricing request.
        return plateSets.recordAtApproval(command);
    }
}
