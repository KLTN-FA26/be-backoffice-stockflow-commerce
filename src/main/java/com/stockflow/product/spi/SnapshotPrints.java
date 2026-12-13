package com.stockflow.product.spi;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * What the approved design behind each customer SKU is printed with (design-3d-print task 3.1), for the customer SKU
 * list the quote editor and the Production Coordinator read. Implemented by {@code design}, which froze the facts on
 * the snapshot a SKU is issued for; here because design depends on product and a dependency the other way would be a
 * cycle. Descriptive only - nothing prices or refuses on it - so absent the design module the facts are simply null.
 */
public interface SnapshotPrints {

    /**
     * @param methodCode  the print method the design was approved for
     * @param methodName  that method's display name now; the code when it left the catalogue
     * @param layout      {@code ONE_SIDE}, {@code TWO_SIDES} or {@code FULL_WRAP}
     * @param colourCount the colours the Production Coordinator confirmed at approval
     * @param plateCount  the plates or screens those colours take
     */
    record Print(String methodCode, String methodName, String layout, int colourCount, int plateCount) {
    }

    /** The print facts of each of {@code designSnapshotIds}, by id, in a fixed number of reads; unknown ids absent. */
    Map<UUID, Print> ofSnapshots(Collection<UUID> designSnapshotIds);
}
