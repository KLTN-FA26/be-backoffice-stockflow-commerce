package com.stockflow.product.spi;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * How many producers declare each print method (design-3d-print plan §3.6, §10 V11;
 * {@code ordering.producer_print_method}). Implemented by {@code order}, which keeps the producers; see the package
 * documentation for why the interface lives here. Nothing is refused on these numbers: they inform.
 */
public interface PrintMethodProducers {

    /**
     * The producers declaring each of {@code printMethodIds}, in one query. A method no producer declares is absent;
     * empty in, empty out.
     */
    Map<UUID, Long> countByMethod(Collection<UUID> printMethodIds);
}
