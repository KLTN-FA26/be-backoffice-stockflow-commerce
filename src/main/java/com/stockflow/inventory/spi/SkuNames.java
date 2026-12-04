package com.stockflow.inventory.spi;

import java.util.Collection;
import java.util.Map;

/**
 * Asks the module that owns the catalogue what each SKU is called, for the carton label (SCRUM-473): printed goods are
 * made to each customer's design, so two SKUs of one cup look alike on a shelf and the name tells a person what is in
 * the box. Implemented by {@code product}; see the package documentation for why the interface lives here.
 */
public interface SkuNames {

    /**
     * Runs in the caller's transaction. One question for a whole label sheet, never one per carton.
     *
     * @param skus SKU codes as inventory stores them
     * @return each of {@code skus} the catalogue knows, mapped to its name; an unknown SKU is absent
     */
    Map<String, String> namesOf(Collection<String> skus);

    /**
     * What each SKU is called, both ways a screen shows it (#454, the carton list): the product it is a variant of and
     * the variant itself ({@link #namesOf}'s name). Runs in the caller's transaction; one question for a whole page.
     *
     * @return each of {@code skus} the catalogue knows; an unknown SKU is absent
     */
    Map<String, ItemNames> itemNamesOf(Collection<String> skus);

    /**
     * A SKU's product name and variant name, the product it is of, and the SKU's own status in the catalogue (a
     * customer's SKU's or a catalogue variant's, by name: ACTIVE, ...) for the item list (#555); and, for a customer's
     * SKU, whose it is (#571): stock is a customer's SKU's, so its owner is what names the item to a warehouse.
     *
     * @param customerSkuId     the row of {@code product.customer_skus}; null for a catalogue variant's code
     * @param ownerCustomerId   null for a catalogue variant's code
     * @param ownerCustomerName null also when the customer module is not loaded
     * @param ownerCustomerCode the owner as a document code spells them ({@code CustomerSummary.code()}); null likewise
     */
    record ItemNames(String productName, String variantName, java.util.UUID productId, String status,
                     java.util.UUID customerSkuId, java.util.UUID ownerCustomerId, String ownerCustomerName,
                     String ownerCustomerCode) {
    }
}
