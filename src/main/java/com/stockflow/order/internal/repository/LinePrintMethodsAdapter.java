package com.stockflow.order.internal.repository;

import com.stockflow.design.api.DesignPrints;
import com.stockflow.order.internal.domain.LinePrintMethods;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * {@link LinePrintMethods} read from the snapshots themselves through {@code design :: api} (task 3.1): the method each
 * snapshot was approved for, frozen with it ({@code design_snapshot.print_method_code}), for the whole production order
 * in one batch - no read per line.
 */
@Component
class LinePrintMethodsAdapter implements LinePrintMethods {

    private final DesignPrints prints;

    LinePrintMethodsAdapter(DesignPrints prints) {
        this.prints = prints;
    }

    @Override
    public Map<UUID, String> methodsOf(Collection<UUID> designSnapshotIds) {
        if (designSnapshotIds == null || designSnapshotIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> methods = new HashMap<>();
        prints.ofSnapshots(designSnapshotIds).forEach((id, print) -> {
            if (print.methodCode() != null) {
                methods.put(id, print.methodCode());
            }
        });
        return methods;
    }
}
