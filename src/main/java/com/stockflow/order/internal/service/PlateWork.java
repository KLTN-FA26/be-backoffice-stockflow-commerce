package com.stockflow.order.internal.service;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * What a SKU's order means for its plates, as Sales read it (owner, 23/12/2026: the amount alone does not tell Sales
 * whether plates are made new, completed, made again or used as they are). The plate fee rule's own answer
 * ({@code PlateFeeRule}), never a second reading of the plate sets.
 *
 * @param decision    {@code REQUIRED}, {@code REFUSED} or {@code NOT_READY}
 * @param reason      {@code PlateFeeRule.Reason}
 * @param methodCode  the print method of the plates; null when neither a set nor an approved design names one
 * @param totalPlates the plates the SKU prints with at once, as its approved design confirms them; null when unknown
 * @param keepUntil   the day the plates are kept until, as the customer is told it; null when there is none
 * @param makings     what the customer pays to have made - with {@code PLATE_COST_MISSING} the one waiting for its price,
 *                    amounts null; empty when nothing is made, or when nobody decided yet what is
 */
@Schema(name = "PlateWork")
public record PlateWork(String decision, String reason, String methodCode, String methodName, Integer totalPlates,
                        LocalDate keepUntil, List<Making> makings) {

    public PlateWork {
        makings = List.copyOf(makings);
    }

    /**
     * One making.
     *
     * @param cause      why it is made ({@code NEW_DESIGN}, {@code PARTIAL}, {@code REMAKE_WORN}, ...)
     * @param plateCount the plates made, not those the SKU prints with
     * @param unitPrice  the price of one plate; null with no price, and for an amount that is not one price times the
     *                   plates (a cost corrected by hand)
     */
    @Schema(name = "PlateMaking")
    public record Making(UUID plateSetId, String cause, int plateCount, BigDecimal unitPrice, BigDecimal amount) {
    }
}
