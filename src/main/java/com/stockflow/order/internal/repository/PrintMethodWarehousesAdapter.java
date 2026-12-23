package com.stockflow.order.internal.repository;

import com.stockflow.product.spi.PrintMethodWarehouses;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The order module's answer to {@link PrintMethodWarehouses} (design-3d-print plan §10 V11, task 3.5): the print methods
 * screen shows, beside a method, how many warehouses print it: those with a workshop declaring it
 * ({@code ordering.workshop_print_method}), whatever the status of either: nothing is refused on the number.
 */
@Component
class PrintMethodWarehousesAdapter implements PrintMethodWarehouses {

    private final WorkshopJpaRepository jpa;

    PrintMethodWarehousesAdapter(WorkshopJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Long> countByMethod(Collection<UUID> printMethodIds) {
        if (printMethodIds == null || printMethodIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Long> counts = new HashMap<>();
        for (Object[] row : jpa.countWarehousesByPrintMethod(printMethodIds)) {
            counts.put((UUID) row[0], (Long) row[1]);
        }
        return counts;
    }
}
