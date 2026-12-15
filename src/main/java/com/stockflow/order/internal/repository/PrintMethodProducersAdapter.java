package com.stockflow.order.internal.repository;

import com.stockflow.product.spi.PrintMethodProducers;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The order module's answer to {@link PrintMethodProducers} (design-3d-print plan §10 V11, task 3.5): the print methods
 * screen shows, beside a method, how many producers declare it. Counted over {@code ordering.producer_print_method},
 * whatever the producer's status: an INACTIVE producer still declares what it prints, and nothing is refused on the
 * number.
 */
@Component
class PrintMethodProducersAdapter implements PrintMethodProducers {

    private final ProducerJpaRepository jpa;

    PrintMethodProducersAdapter(ProducerJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Long> countByMethod(Collection<UUID> printMethodIds) {
        if (printMethodIds == null || printMethodIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Long> counts = new HashMap<>();
        for (Object[] row : jpa.countByPrintMethod(printMethodIds)) {
            counts.put((UUID) row[0], (Long) row[1]);
        }
        return counts;
    }
}
