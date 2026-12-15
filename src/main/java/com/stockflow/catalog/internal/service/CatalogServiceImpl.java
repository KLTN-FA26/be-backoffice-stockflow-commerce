package com.stockflow.catalog.internal.service;

import com.stockflow.catalog.api.CatalogService;
import com.stockflow.catalog.api.PriceSchedule;
import com.stockflow.catalog.internal.domain.StandardPriceRepository;
import com.stockflow.common.domain.Money;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.Optional;

/**
 * The catalog's price for the other modules, read-only: the variant's standard price, a reference only (13 BR-04,
 * 2026-11-26; P3). There is no customer's own price any more (B2.4): a quote is priced from the SKU's cost and the
 * margin bands. Nothing here is priced for checkout or locked for one - the customer does not place orders (kltn-docs
 * 14 BR-01, BR-02; team plan 5-2).
 */
@Service
@Transactional(readOnly = true)
class CatalogServiceImpl implements CatalogService {

    private final StandardPriceRepository standardPrices;

    CatalogServiceImpl(StandardPriceRepository standardPrices) {
        this.standardPrices = standardPrices;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PriceSchedule> standardPrice(String sku) {
        if (sku == null || sku.isBlank()) {
            return Optional.empty();
        }
        return standardPrices.find(sku.strip().toUpperCase(Locale.ROOT)).map(price -> new PriceSchedule(
                price.sku(), price.moq(), price.tiers().stream().map(tier -> new PriceSchedule.Tier(tier.minQuantity(),
                        new Money(tier.unitPrice(), Money.VND))).toList(), PriceSchedule.Measure.CARTON));
    }
}
