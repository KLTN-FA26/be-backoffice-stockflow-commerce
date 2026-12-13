package com.stockflow.design.internal.service;

import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.DesignPrints;
import com.stockflow.product.spi.SnapshotPrints;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Answers product's {@link SnapshotPrints} from {@link DesignPrints}: the same frozen columns a quote or an order line
 * shows, without the inks and the over-limit reason, which the customer SKU list has no use for.
 */
@Component
class SnapshotPrintsAdapter implements SnapshotPrints {

    private final DesignPrints prints;

    SnapshotPrintsAdapter(DesignPrints prints) {
        this.prints = prints;
    }

    @Override
    public Map<UUID, Print> ofSnapshots(Collection<UUID> designSnapshotIds) {
        Map<UUID, Print> found = new HashMap<>();
        prints.ofSnapshots(designSnapshotIds).forEach((id, print) -> found.put(id, of(print)));
        return found;
    }

    static Print of(DesignPrint print) {
        return new Print(print.methodCode(), print.methodName(), print.layout(), print.colourCount(),
                print.plateCount());
    }
}
