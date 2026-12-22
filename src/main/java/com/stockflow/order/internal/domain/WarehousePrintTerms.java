package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

/**
 * What a warehouse states for one print method it declares: the fewest pieces it prints an order of the method for, and
 * the working days printing takes there ({@code ordering.warehouse_print_method}). Either may be left unstated (null):
 * the method's default is then in force ({@link #effective}).
 *
 * <p>Shown on the warehouse's profile and on the production order lines printed there, never a refusal: a line below the
 * minimum is flagged for the coordinator to settle, and no date is worked out from the lead time (owner rule 2026-12-14:
 * descriptive only).</p>
 *
 * <p>Stated twice (CLAUDE.md §7): {@code ck_warehouse_print_method_min_order_quantity} and
 * {@code ck_warehouse_print_method_lead_time_days} refuse what the constructor refuses.</p>
 *
 * @param minOrderQuantity pieces, above 0; null = the method's
 * @param leadTimeDays     working days, 1-365; null = the method's
 */
public record WarehousePrintTerms(Integer minOrderQuantity, Integer leadTimeDays) {

    /** Nothing stated: the method's figures are in force. */
    public static final WarehousePrintTerms NONE = new WarehousePrintTerms(null, null);

    /** A lead time beyond a year is a typing mistake, as the method's own bound says. */
    public static final int MAX_LEAD_TIME_DAYS = 365;

    public WarehousePrintTerms {
        if (minOrderQuantity != null && minOrderQuantity < 1) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A warehouse's minimum order quantity for a print method is at least 1 piece");
        }
        if (leadTimeDays != null && (leadTimeDays < 1 || leadTimeDays > MAX_LEAD_TIME_DAYS)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A warehouse's lead time for a print method is 1 to 365 working days");
        }
    }

    /**
     * The figures in force: each one this warehouse states, else the method's default (either may still be null when
     * neither states it).
     */
    public WarehousePrintTerms effective(Integer methodMinOrderQuantity, Integer methodLeadTimeDays) {
        return new WarehousePrintTerms(minOrderQuantity != null ? minOrderQuantity : methodMinOrderQuantity,
                leadTimeDays != null ? leadTimeDays : methodLeadTimeDays);
    }
}
