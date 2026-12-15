package com.stockflow.order.internal.service;

import com.stockflow.design.api.DesignRevisions;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The SKU a customer SKU's design revises (ADR-0021; KE-HOACH 3.11.4b, BR-Q31): its approved snapshot's parent, read
 * through {@code design :: api DesignRevisions}, and the SKU issued for that parent, through {@code product :: api
 * CustomerSkus} - two modules' facts joined here, never by a cross-schema join. Two reads whatever the count.
 */
@Component
class SkuRevisions {

    private final DesignRevisions revisions;
    private final CustomerSkus customerSkus;

    SkuRevisions(DesignRevisions revisions, CustomerSkus customerSkus) {
        this.revisions = revisions;
        this.customerSkus = customerSkus;
    }

    /** The SKU {@code sku} revises; empty when its design revises none, or the design it revises has no SKU. */
    Optional<CustomerSku> parentOf(CustomerSku sku) {
        return Optional.ofNullable(parentsOf(List.of(sku)).get(sku.sku()));
    }

    /** {@link #parentOf} of each of {@code skus}, by SKU code; a SKU that revises none is absent. */
    Map<String, CustomerSku> parentsOf(Collection<CustomerSku> skus) {
        List<UUID> snapshots = skus.stream().map(CustomerSku::designSnapshotId).filter(Objects::nonNull).distinct()
                .toList();
        Map<UUID, UUID> parents = revisions.parentsOf(snapshots);
        if (parents.isEmpty()) {
            return Map.of();
        }
        Map<UUID, CustomerSku> parentSkus = customerSkus.ofSnapshots(parents.values());
        Map<String, CustomerSku> found = new HashMap<>();
        for (CustomerSku sku : skus) {
            UUID parent = sku.designSnapshotId() == null ? null : parents.get(sku.designSnapshotId());
            CustomerSku parentSku = parent == null ? null : parentSkus.get(parent);
            if (parentSku != null && !parentSku.id().equals(sku.id())) {
                found.put(sku.sku(), parentSku);
            }
        }
        return found;
    }
}
