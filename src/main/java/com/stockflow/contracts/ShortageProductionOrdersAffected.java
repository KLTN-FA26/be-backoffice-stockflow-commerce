package com.stockflow.contracts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Published by the <b>order</b> module when "Giảm số thùng" was carried out on a shortage card and production orders of
 * the batch covered the cartons dropped (kltn-docs 17 §4.14 step 58; owner decision UNH-R2-1129): the production
 * coordinators are told what happened to them. Published after commit; delivered at least once, so a listener must make a
 * repeat harmless.
 *
 * <p>Facts only: the codes of the production orders, never their lines. A draft production order was
 * made to make exactly that much less ({@code loweredCodes}; one left with nothing was cancelled, which is lowering it to
 * zero); any other one is left as it is: nothing is changed by the system and the coordinator decides
 * ({@code decideCodes}).</p>
 *
 * @param cardCode          the card's code "TT-yyyyMMdd-NNNN", for the notice's words
 * @param orderNumber       the order's number, for the same
 * @param droppedCartons    the cartons the card dropped
 * @param loweredCodes      production orders that now make fewer cartons (or none: cancelled); never null
 * @param decideCodes       production orders not drafts any more (sent, in production...) that covered the part: the coordinator decides;
 *                          never null
 * @param shippingWarehouseId the order's shipping warehouse, whose coordinators are told; null when the order has none
 */
public record ShortageProductionOrdersAffected(UUID cardId, String cardCode, UUID orderId, String orderNumber,
                                               int droppedCartons, List<String> loweredCodes, List<String> decideCodes,
                                               UUID shippingWarehouseId, Instant occurredAt) {

    public ShortageProductionOrdersAffected {
        loweredCodes = loweredCodes == null ? List.of() : List.copyOf(loweredCodes);
        decideCodes = decideCodes == null ? List.of() : List.copyOf(decideCodes);
    }
}
