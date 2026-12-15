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
    private final ParentCostSheetCopier parentCostSheets;

    PlateSetsAdapter(PlateSetService plateSets, ParentCostSheetCopier parentCostSheets) {
        this.plateSets = plateSets;
        this.parentCostSheets = parentCostSheets;
    }

    @Override
    public Options optionsFor(String methodCode, UUID parentSnapshotId) {
        return plateSets.optionsFor(methodCode, parentSnapshotId);
    }

    @Override
    public UUID record(RecordPlates command) {
        UUID set = plateSets.recordAtApproval(command);
        parentCostSheets.copyFor(command, set); // B2.8 T2: REUSE_PARENT copies the parent SKU's cost sheet in force
        return set;
    }
}
