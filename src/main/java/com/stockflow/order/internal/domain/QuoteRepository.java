package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port of quotes ({@code ordering.quote} and its lines, tiers and history). */
public interface QuoteRepository {

    Optional<Quote> findById(UUID id);

    /**
     * Loads the quote and locks its row until the transaction ends: the customer accepting while Sales
     * edits, or two conversions at once, are serialised here, and the second sees the first's result.
     */
    Optional<Quote> findByIdForUpdate(UUID id);

    Optional<Quote> findByRequestId(UUID requestId);

    /** The quotes of {@code ids} with their lines and fee lines, in a fixed number of statements; unknown ids absent. */
    List<Quote> findAllById(java.util.Collection<UUID> ids);

    /**
     * Serialises creators of the same request id for the rest of the transaction, so a retried
     * "create" finds the first one's quote instead of racing it into the unique index.
     */
    void lockRequest(UUID requestId);

    /** Inserts or writes the quote, its lines and tiers; flushed, so a constraint fails here. */
    Quote save(Quote quote);

    /**
     * Moves the quote's version and its last change, for a change only its fee lines carry: whoever has the quote open
     * is told it changed instead of sending a total they have not seen, and the list puts it first.
     */
    void touch(UUID quoteId, Instant at);

    /**
     * One history row per transition. {@code offer} is the commercial content as sent, kept as JSON on
     * the SENT rows so later revisions cannot rewrite what the customer saw.
     */
    void recordTransition(UUID quoteId, int revision, QuoteStatus from, QuoteStatus to, String reason,
                          String offer, Instant at, UUID by);

    /** Sent quotes whose validity has passed, oldest first, at most {@code limit}. */
    List<UUID> sentAndExpiredBy(Instant now, int limit);

    /** {@code QT-yyyyMMdd-nnnn} from {@code platform.document_sequence}, in the caller's transaction. */
    String nextNumber(LocalDate day);

    /**
     * Flow audit 2026-12-03 §6.5: the supplementary quote of the order still open (DRAFT, SENT, CHANGES_REQUESTED, or
     * ACCEPTED inside the transaction applying it), if any; {@code uk_quote_supplement_live} keeps it to one.
     */
    Optional<UUID> liveSupplementOf(UUID orderId);

    /** §6.3: n of the next {@code -BSn} of the base quote. Read under the order's lock, which every opening takes. */
    int nextSupplementNumber(UUID baseQuoteId);

    /**
     * Plan 2 of 2026-12-04, section C: adds the delivery dates a request the quote answers suggested to the ones it
     * keeps ({@code suggested_delivery_dates}) - each once, ascending, the earliest
     * {@value #MAX_SUGGESTED_DELIVERY_DATES}. Not part of the quote's terms: Sales never edit them, and the quote's
     * version does not move.
     */
    void suggestDeliveryDates(UUID quoteId, java.util.Collection<LocalDate> dates);

    /** {@code ck_quote_suggested_delivery_dates}. */
    int MAX_SUGGESTED_DELIVERY_DATES = 20;
}
