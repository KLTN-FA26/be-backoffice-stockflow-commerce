package com.stockflow.product.spi;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * How many warehouses print each print method (design-3d-print plan §3.6, §10 V11;
 * {@code ordering.workshop_print_method}): one with several workshops printing it counts once. Implemented by {@code order},
 * which keeps the workshops; see the package documentation for why the interface lives here. Nothing is refused on
 * these numbers: they inform.
 */
public interface PrintMethodWarehouses {

    /**
     * The warehouses printing each of {@code printMethodIds}, in one query. A method no warehouse prints is absent;
     * empty in, empty out.
     */
    Map<UUID, Long> countByMethod(Collection<UUID> printMethodIds);
}
