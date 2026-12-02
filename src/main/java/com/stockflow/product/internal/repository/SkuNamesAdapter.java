package com.stockflow.product.internal.repository;

import com.stockflow.customer.api.CustomerSummaries;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.inventory.spi.SkuNames;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Inventory's question of {@code inventory :: spi} for the carton label (SCRUM-473) and the carton list (#454): what
 * each SKU is called - the name a customer's SKU is quoted and ordered by. Stock is a customer's SKU's, a row of
 * {@code product.customer_skus} since V20270105000100, so that table is read first; a catalogue variant's code is
 * answered from {@code product.variants} for completeness (a code is in one table only). One query per table for a
 * whole label sheet, the second only for codes the first did not know. The owners of a page's customer SKUs (#571) are
 * one more question, of {@code customer :: api}.
 */
@Repository
class SkuNamesAdapter implements SkuNames {

    private final CustomerSkuJpaRepository customerSkus;
    private final VariantJpaRepository variants;
    /** Absent when the customer module is not loaded: the owner is then known by id only. */
    private final ObjectProvider<CustomerSummaries> customers;

    SkuNamesAdapter(CustomerSkuJpaRepository customerSkus, VariantJpaRepository variants,
                    ObjectProvider<CustomerSummaries> customers) {
        this.customerSkus = customerSkus;
        this.variants = variants;
        this.customers = customers;
    }

    @Override
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public Map<String, String> namesOf(Collection<String> skus) {
        List<String> wanted = skus.stream().distinct().toList();
        if (wanted.isEmpty()) {
            return Map.of();
        }
        Map<String, String> names = new HashMap<>();
        for (Object[] row : customerSkus.namesBySku(wanted)) {
            names.put((String) row[0], (String) row[1]);
        }
        List<String> rest = wanted.stream().filter(sku -> !names.containsKey(sku)).toList();
        if (!rest.isEmpty()) {
            for (Object[] row : variants.namesBySku(rest)) {
                names.put((String) row[0], (String) row[1]);
            }
        }
        return names;
    }

    @Override
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public Map<String, ItemNames> itemNamesOf(Collection<String> skus) {
        List<String> wanted = skus.stream().distinct().toList();
        if (wanted.isEmpty()) {
            return Map.of();
        }
        Map<String, ItemNames> names = new HashMap<>();
        List<Object[]> owned = customerSkus.itemNamesBySku(wanted);
        CustomerSummaries summaries = customers.getIfAvailable();
        Map<UUID, CustomerSummary> owners = summaries == null || owned.isEmpty() ? Map.of()
                : summaries.summariesOf(owned.stream().map(row -> (UUID) row[6]).distinct().toList());
        for (Object[] row : owned) {
            UUID ownerId = (UUID) row[6];
            CustomerSummary owner = owners.get(ownerId);
            names.put((String) row[0], new ItemNames((String) row[1], (String) row[2], (UUID) row[3],
                    String.valueOf(row[4]), (UUID) row[5], ownerId, owner == null ? null : owner.fullName(),
                    owner == null ? null : owner.code()));
        }
        List<String> rest = wanted.stream().filter(sku -> !names.containsKey(sku)).toList();
        if (!rest.isEmpty()) {
            for (Object[] row : variants.itemNamesBySku(rest)) {
                names.put((String) row[0], new ItemNames((String) row[1], (String) row[2], (UUID) row[3],
                        String.valueOf(row[4]), null, null, null, null));
            }
        }
        return names;
    }
}
