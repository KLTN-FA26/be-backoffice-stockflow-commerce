package com.stockflow.order.internal.service;

import com.stockflow.contracts.CostSheetPublished;
import com.stockflow.order.internal.domain.CostBands;
import com.stockflow.order.internal.domain.PriceTier;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteFloorCheck;
import com.stockflow.order.internal.domain.QuoteLine;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.repository.DraftQuoteTiers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * Prices the draft lines a new cost makes priceable (B2.3; KE-HOACH 3.5): when a SKU's cost sheet is published, every
 * line of that SKU still unpriced on a DRAFT quote not waiting for approval takes its suggested price, as a line drawn
 * up after the cost would have. A line Sales priced is never touched, and a quote sent or waiting keeps the bands it
 * was sent with (KE-HOACH 3.7).
 *
 * <p>After the publication commits, one transaction per quote, each under the quote's row lock - the lock every writer
 * of a quote takes first - so a quote Sales are saving at that moment is priced after their save or not at all, and one
 * quote that cannot be priced leaves the others priced.</p>
 */
@Component
class CostSheetPublishedListener {

    private static final Logger log = LoggerFactory.getLogger(CostSheetPublishedListener.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final DraftQuoteTiers drafts;
    private final QuoteRepository quotes;
    private final MarginPolicyReader marginPolicies;
    private final TransactionTemplate perQuote;
    private final Clock clock;

    CostSheetPublishedListener(DraftQuoteTiers drafts, QuoteRepository quotes, MarginPolicyReader marginPolicies,
                               PlatformTransactionManager transactions, Clock clock) {
        this.drafts = drafts;
        this.quotes = quotes;
        this.marginPolicies = marginPolicies;
        this.perQuote = new TransactionTemplate(transactions);
        this.perQuote.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
    }

    @ApplicationModuleListener
    public void on(CostSheetPublished event) {
        List<UUID> waiting = drafts.unpricedDraftsOf(event.sku());
        int priced = 0;
        for (UUID quoteId : waiting) {
            try {
                Integer lines = perQuote.execute(status -> price(quoteId, event.sku()));
                priced += lines == null ? 0 : lines;
            } catch (RuntimeException e) {
                log.warn("Quote {}: lines of {} could not take their suggested price: {}", quoteId, event.sku(),
                        e.getMessage());
            }
        }
        if (priced > 0) {
            log.info("Cost sheet {} of {}: {} draft line(s) took their suggested price", event.costSheetId(),
                    event.sku(), priced);
        }
    }

    private int price(UUID quoteId, String sku) {
        Quote quote = quotes.findByIdForUpdate(quoteId).orElse(null);
        if (quote == null || quote.status() != com.stockflow.order.internal.domain.QuoteStatus.DRAFT
                || quote.priceReviewPending()) {
            return 0;
        }
        CostBands bands = marginPolicies.bandsOf(List.of(sku), LocalDate.ofInstant(clock.instant(), BUSINESS_ZONE));
        int priced = 0;
        for (QuoteLine line : quote.offer().lines()) {
            if (!line.sku().code().equals(sku) || line.priced() || !QuoteFloorCheck.measured(line)) {
                continue;
            }
            CostBands.Reading reading = bands.read(sku, line.quantity());
            if (reading.priced() && quote.priceUnpricedLine(line.id(),
                    PriceTier.of(line.quantity(), reading.band().suggestedUnitPrice()))) {
                priced++;
            }
        }
        if (priced > 0) {
            quotes.save(quote);
        }
        return priced;
    }
}
