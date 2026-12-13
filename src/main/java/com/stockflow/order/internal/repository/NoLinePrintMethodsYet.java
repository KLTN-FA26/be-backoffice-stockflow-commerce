package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.LinePrintMethods;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * {@link LinePrintMethods} until the design module says which method a snapshot was approved for: every line has none,
 * so no line is checked against its producer's declared methods and every production order is drawn up and sent as
 * before. The snapshot's method ({@code design_snapshot.print_method_code}) reaches the design api with task 3.1 of the
 * design-3d-print plan, which replaces this class with an adapter reading it through {@code SkuDesign}.
 */
@Component
class NoLinePrintMethodsYet implements LinePrintMethods {

    @Override
    public Map<UUID, String> methodsOf(Collection<UUID> designSnapshotIds) {
        return Map.of();
    }
}
