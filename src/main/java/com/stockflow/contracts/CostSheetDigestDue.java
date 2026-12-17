package com.stockflow.contracts;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Published by <b>order</b>'s {@code CostSheetDigestJob} at {@code cost_digest_time} (08:00 Vietnam time) on a working
 * day (ADR-0021; KE-HOACH 3.2c T4; THIET-KE j): the cost sheets saved since the last digest - entered, extended or
 * copied - for the Sales Manager's one daily digest, which replaces a notice per sheet. Not published on a day with
 * none. Facts only, no cost.
 *
 * @param day    the business day (Vietnam) of the digest: one notice per day, a replay tells nobody twice
 * @param sheets the sheets of the digest, in the order they were saved
 */
public record CostSheetDigestDue(LocalDate day, List<Sheet> sheets) {

    public CostSheetDigestDue {
        sheets = sheets == null ? List.of() : List.copyOf(sheets);
    }

    /**
     * One sheet.
     *
     * @param origin           {@code ENTERED}, {@code EXTENDED} or {@code COPIED_FROM_PARENT}
     * @param previousOverride the sheet it replaced carried a SKU band of its own: the line asks "Giữ như bảng
     *                         trước?" - except on an extension, whose band follows it (KE-HOACH T1b)
     */
    public record Sheet(UUID sheetId, String sku, UUID customerId, String origin, boolean previousOverride) {
    }
}
