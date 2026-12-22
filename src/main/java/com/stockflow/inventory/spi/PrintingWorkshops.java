package com.stockflow.inventory.spi;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * Asks the module that owns production orders which workshop printed the goods of one: a lot knows its production order
 * only by id and code, and the trace report says where the goods were printed. Implemented by {@code order}, which
 * depends on {@code inventory :: api}; see the package documentation for why the interface lives here.
 */
public interface PrintingWorkshops {

    /** One question for a whole page. Each of {@code productionOrderIds} that is a production order, mapped to its workshop. */
    Map<UUID, Workshop> workshopsOf(Collection<UUID> productionOrderIds);

    /** A workshop as a screen names it: by the name it had when the production order was sent. */
    record Workshop(UUID id, String code, String name) {
    }
}
