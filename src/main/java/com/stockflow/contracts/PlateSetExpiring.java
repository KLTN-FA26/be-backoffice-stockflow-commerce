package com.stockflow.contracts;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Published by <b>order</b>'s {@code PlateSetExpiryNoticeJob} (LUONG-NGHIEP-VU 4.4; KE-HOACH 3.11; THIET-KE j; B3.4):
 * the storage period of a kept plate set ends within {@code plate_setting.expiry_notice_days}, so the Production
 * Coordinator and the customer's Sales are told - Sales to ask the customer to reorder before the plates must be paid
 * for again. Once per set and period ({@code ordering.plate_set_expiry_notice}); an extension or a new production
 * starts a new period, announced in its turn. Facts only: no cost.
 *
 * @param plateSetId the set
 * @param skus       the set's SKUs of {@code customerId}, in SKU order
 * @param customerId the customer whose SKUs print with it; null only when none of its SKUs has an owner on record
 * @param keepUntil  the last day the plates are kept (the period announced)
 * @param day        the business day (Vietnam) it was announced on
 */
public record PlateSetExpiring(UUID plateSetId, List<String> skus, UUID customerId, LocalDate keepUntil,
                               LocalDate day) {

    public PlateSetExpiring {
        skus = skus == null ? List.of() : List.copyOf(skus);
    }
}
