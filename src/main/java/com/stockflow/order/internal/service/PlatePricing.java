package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.PlatePrice;
import com.stockflow.order.internal.domain.PlatePriceList;
import com.stockflow.order.internal.repository.PlatePriceChangeJpaRepository;
import com.stockflow.order.internal.repository.PlatePriceJpaRepository;
import com.stockflow.order.internal.repository.PlateSetJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.PrintProductTypeSummary;
import com.stockflow.product.api.PrintProductTypes;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * What one plate costs a plate set: the row of the Sales Manager's list its print method and print product type take
 * ({@link PlatePriceList}), and the lock that keeps a birth and a save apart.
 *
 * <p>A set's print product type is that of its SKUs' variants. SKUs share plates only when one reuses or revises the
 * other's design, so they are of one type in practice; should they differ, the first SKU in code order with an active
 * type decides, so the same set always reads the same price. An INACTIVE type is skipped: the general price applies.</p>
 */
@Component
class PlatePricing {

    private final PlatePriceJpaRepository prices;
    private final PlatePriceChangeJpaRepository changes;
    private final PlateSetJpaRepository locks;
    private final CustomerSkus customerSkus;
    private final PrintProductTypes printProductTypes;

    PlatePricing(PlatePriceJpaRepository prices, PlatePriceChangeJpaRepository changes, PlateSetJpaRepository locks,
                 CustomerSkus customerSkus, PrintProductTypes printProductTypes) {
        this.prices = prices;
        this.changes = changes;
        this.locks = locks;
        this.customerSkus = customerSkus;
        this.printProductTypes = printProductTypes;
    }

    /**
     * The price of one plate for a set of {@code methodCode} being born for {@code skus}, or null when the list has
     * none. Read under the shared price lock, after the plate locks of the SKUs: a price saved before this committed is
     * seen here, and one saved after waits for this birth to commit, then finds the set.
     */
    BigDecimal atBirth(String methodCode, Collection<String> skus) {
        PlatePriceList list = lockedForReading(methodCode);
        UUID set = new UUID(0, 0);
        return list.unitPriceOf(typesOf(Map.of(set, List.copyOf(skus))).get(set));
    }

    /** The method's prices as they are now, no save of one going on until this transaction ends. */
    PlatePriceList lockedForReading(String methodCode) {
        locks.lockKeyShared(key(methodCode));
        return listsOf(List.of(methodCode)).get(methodCode);
    }

    /** Before a price of the method is saved or removed: waits for the births reading it, and they for it. */
    void lockForSaving(String methodCode) {
        locks.lockKey(key(methodCode));
    }

    /** The prices of each of {@code methodCodes}, in one statement; a method without any has an empty list. */
    Map<String, PlatePriceList> listsOf(Collection<String> methodCodes) {
        if (methodCodes.isEmpty()) {
            return Map.of();
        }
        Map<String, List<PlatePrice>> byMethod = prices.pricesOf(methodCodes).stream()
                .collect(Collectors.groupingBy(PlatePrice::methodCode));
        return methodCodes.stream().distinct().collect(Collectors.toMap(code -> code,
                code -> new PlatePriceList(byMethod.getOrDefault(code, List.of()))));
    }

    /** What one plate of {@code methodCode} costs a design drawn on {@code variantId}; null with no price. */
    BigDecimal ofVariant(String methodCode, UUID variantId) {
        PrintProductTypeSummary type = variantId == null ? null
                : printProductTypes.ofVariants(List.of(variantId)).get(variantId);
        return listsOf(List.of(methodCode)).get(methodCode)
                .unitPriceOf(type == null || !type.active() ? null : type.id());
    }

    /**
     * The active print product type of each set, by the SKUs it prints; a set with none is missing. A fixed number of
     * statements whatever the sets.
     */
    Map<UUID, UUID> typesOf(Map<UUID, List<String>> skusBySet) {
        Set<String> skus = new HashSet<>();
        skusBySet.values().forEach(skus::addAll);
        if (skus.isEmpty()) {
            return Map.of();
        }
        Map<String, CustomerSku> known = customerSkus.findAll(skus);
        Map<UUID, PrintProductTypeSummary> types = printProductTypes.ofVariants(known.values().stream()
                .map(CustomerSku::sourceVariantId).filter(Objects::nonNull).collect(Collectors.toSet()));
        Map<UUID, UUID> found = new HashMap<>();
        skusBySet.forEach((set, own) -> new TreeSet<>(own).stream().map(known::get).filter(Objects::nonNull)
                .map(CustomerSku::sourceVariantId).filter(Objects::nonNull).map(types::get).filter(Objects::nonNull)
                .filter(PrintProductTypeSummary::active).findFirst().ifPresent(type -> found.put(set, type.id())));
        return found;
    }

    /** When the method's prices last changed; null when it never had one. */
    Instant lastChangeOf(String methodCode) {
        return changes.lastChangeOf(methodCode).orElse(null);
    }

    private static String key(String methodCode) {
        return "plate-price:" + methodCode;
    }
}
