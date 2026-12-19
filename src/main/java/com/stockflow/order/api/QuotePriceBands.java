package com.stockflow.order.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * The floor and the suggested price of a SKU at a number of cartons, as the quote's own price check reads them today
 * (ADR-0021; B2.4): the cost sheet in force, the break at or below the cartons, the margin pair of its layer, the
 * rounding. Published for the back-office assistant's price review beside the quote price approval, which since B2.4
 * reads these in place of the customer's own price list (owner decision 15/12/2026: no price per customer or group).
 *
 * <p><b>Never the cost, nor the markup percents.</b> The floor and the suggested price are what Sales read on the
 * quote's price check; the cost is the Accountant's, and a figure that would let a reader work it back out is not
 * published here. The quote's send and its approval decide by its own check and its frozen snapshot, never by this.</p>
 *
 * <p><b>Today or as sent.</b> A draft - also one waiting for the price review - is judged on today's band, as approving
 * re-reads the band of the approval day (owner decision D1, 16/12/2026): {@link #bandsOf}. A quote that left the draft
 * is judged on the band frozen on its breaks at sending: {@link #sentBandsOf}.</p>
 */
public interface QuotePriceBands {

    /** A SKU at a number of cartons (a price break starts there, or a line proposes that many). */
    record Asked(String sku, int cartons) {
    }

    /**
     * @param floorUnitPrice     the lowest price of one piece Sales may send without the Sales Manager
     * @param suggestedUnitPrice the price of one piece the margin policy aims at
     * @param costValidUntil     the last day the cost behind both is in force
     */
    record Band(BigDecimal floorUnitPrice, BigDecimal suggestedUnitPrice, LocalDate costValidUntil) {
    }

    /**
     * The band of each of {@code asked} today. A SKU at cartons with no cost in force covering them (no sheet, the sheet
     * expired, fewer cartons than its lowest break) is absent: there is no floor to read. Null or empty in, empty out.
     * A fixed number of statements whatever the number asked.
     * Read from the sheets of the pricing request quote {@code quoteId} was drawn from (quote rework 18/12): a quote of
     * before reads none.
     */
    Map<Asked, Band> bandsOf(UUID quoteId, Collection<Asked> asked);

    /**
     * The band each carton line of a quote that left the draft was sent with (owner decision D1, 16/12/2026): the
     * snapshot frozen on the price break at the line's proposed cartons when the quote was sent, keyed by the quote
     * line's id - what the approval and the customer's offer were measured against, whatever the cost or the margin
     * policy say today. A line with no snapshot there (a KEEP line of a supplement, a line drafted before 4B-2, a quote
     * sent before B2.3, a draft never sent, fewer cartons than its first break) is absent. One statement.
     */
    Map<UUID, Band> sentBandsOf(UUID quoteId);
}
