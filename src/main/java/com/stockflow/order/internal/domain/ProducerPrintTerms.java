package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

/**
 * What a producer states for one print method it declares: the fewest pieces it takes an order of the method for, and
 * the working days printing takes there ({@code ordering.producer_print_method}). Either may be left unstated (null):
 * the method's default is then in force ({@link #effective}).
 *
 * <p>Shown on the producer and on the production order lines given to it, never a refusal: a line below the minimum is
 * flagged for the coordinator to settle with the producer, and no date is worked out from the lead time (owner rule
 * 2026-12-14: descriptive only).</p>
 *
 * <p>Stated twice (CLAUDE.md §7): {@code ck_producer_print_method_min_order_quantity} and
 * {@code ck_producer_print_method_lead_time_days} refuse what the constructor refuses.</p>
 *
 * @param minOrderQuantity pieces, above 0; null = the method's
 * @param leadTimeDays     working days, 1-365; null = the method's
 */
public record ProducerPrintTerms(Integer minOrderQuantity, Integer leadTimeDays) {

    /** Nothing stated: the method's figures are in force. */
    public static final ProducerPrintTerms NONE = new ProducerPrintTerms(null, null);

    /** A lead time beyond a year is a typing mistake, as the method's own bound says. */
    public static final int MAX_LEAD_TIME_DAYS = 365;

    public ProducerPrintTerms {
        if (minOrderQuantity != null && minOrderQuantity < 1) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A producer's minimum order quantity for a print method is at least 1 piece");
        }
        if (leadTimeDays != null && (leadTimeDays < 1 || leadTimeDays > MAX_LEAD_TIME_DAYS)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "A producer's lead time for a print method is 1 to 365 working days");
        }
    }

    /**
     * The figures in force: each one this producer states, else the method's default (either may still be null when
     * neither states it).
     */
    public ProducerPrintTerms effective(Integer methodMinOrderQuantity, Integer methodLeadTimeDays) {
        return new ProducerPrintTerms(minOrderQuantity != null ? minOrderQuantity : methodMinOrderQuantity,
                leadTimeDays != null ? leadTimeDays : methodLeadTimeDays);
    }
}
