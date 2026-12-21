package com.stockflow.contracts;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Published by <b>order</b>'s {@code CostSheetExpiryReminderJob} once a working day (ADR-0021; KE-HOACH 3.2c T1;
 * THIET-KE j): the cost sheets in force whose last day falls within {@code cost_expiry_notice_days} (7), the Accountant
 * is told in one notice. Not published on a day with none. Facts only, no cost.
 *
 * @param day    the business day (Vietnam) it is about: one notice per day, a replay tells nobody twice
 * @param sheets the sheets, the SKUs in use first (an open quote request, a draft, or an order within 12 months), then
 *               the others; each by its last day
 */
public record CostSheetsExpiring(LocalDate day, List<Sheet> sheets) {

    public CostSheetsExpiring {
        sheets = sheets == null ? List.of() : List.copyOf(sheets);
    }

    /** One sheet: {@code inUse} puts it first in the notice. */
    public record Sheet(UUID sheetId, String sku, UUID customerId, LocalDate validUntil, boolean inUse) {
    }
}
