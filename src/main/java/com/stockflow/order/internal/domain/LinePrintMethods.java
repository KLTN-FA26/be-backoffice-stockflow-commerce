package com.stockflow.order.internal.domain;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The print method each production order line is printed by (design-3d-print plan §3.6, §10.0 decision QC; task 3.5).
 * A line is printed to the approved design snapshot its customer SKU was issued for, so the method is that snapshot's:
 * the method the design was approved for, frozen with it. A port, not a call on {@code design :: api} in the service,
 * so the rule that reads it ({@code WarehousePrintCapability}) is proven without a design module.
 */
public interface LinePrintMethods {

    /**
     * The print method code of each of {@code designSnapshotIds} that has one, by snapshot id, in a fixed number of
     * reads. A snapshot approved with no method chosen is absent: its lines are not checked. Empty in, empty out.
     */
    Map<UUID, String> methodsOf(Collection<UUID> designSnapshotIds);
}
