package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.internal.domain.FreightBudgetMath;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.repository.QuoteSearch;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Pricing plan 2026-12-03 section 5: per order and per delivery batch, the shipping fee the customer is charged against
 * the vehicle budget its quote was sent with - the profit and loss of carriage, a staff figure (Q2) the customer never
 * reads. Where the screen goes is open (D133); this only answers it.
 *
 * <p><b>What is compared.</b> Charged: the order's SHIPPING_FEE excl. VAT, and per batch each line's shipping surcharge
 * per carton times its cartons in that batch. Budget: the vehicle cost of each batch kept on the SENT budget row of the
 * quote the order was converted from, plus the contingency in force then (VC-4); and beside it the shipping fee by
 * distance that send suggested. A supplementary quote changes the lines charged, not the budget kept at the first send
 * (the budget of a supplement is not compared here). Nothing is written.</p>
 */
@Service
public class OrderFreightMarginService {

    /**
     * One delivery batch.
     *
     * @param charged       surcharge x cartons over the lines with a surcharge and a split; null when no line has both
     * @param vehicleCost   the batch's vehicles as priced at the send, excl. VAT; null when not priced
     * @param vehicleBudget the cost plus the contingency, whole VND
     * @param margin        charged - budget; null without both
     */
    public record BatchMargin(int batchNo, BigDecimal charged, BigDecimal vehicleCost, BigDecimal vehicleBudget,
                              BigDecimal distanceFee, BigDecimal margin) {
    }

    /**
     * @param budgetStatus  PRICED / NOT_PRICED as the send kept it; null when the quote was sent with no budget
     * @param margin        shippingFeeCharged - vehicleBudget; null without a budget
     * @param marginPercent margin x 100 / vehicleBudget, two decimals; null without a budget above 0
     */
    public record Margin(UUID orderId, String orderNumber, UUID quoteId, Integer quoteRevision, String budgetStatus,
                         String notPricedReason, BigDecimal contingencyPercent, BigDecimal shippingFeeCharged,
                         BigDecimal vehicleCost, BigDecimal vehicleBudget, BigDecimal distanceFee, BigDecimal margin,
                         BigDecimal marginPercent, List<BatchMargin> batches) {
    }

    private final OrderRepository orders;
    private final QuoteSearch quotes;
    private final QuoteShippingEstimateService estimates;

    OrderFreightMarginService(OrderRepository orders, QuoteSearch quotes, QuoteShippingEstimateService estimates) {
        this.orders = orders;
        this.quotes = quotes;
        this.estimates = estimates;
    }

    /**
     * No customer ownership check (owner decision 2026-12-04): the figure is read under {@code reporting-freight-pnl},
     * the Sales Manager's, the accountant's and the administrator's, who read every customer's - as the period report
     * does; 14 BR-25 guards Sales acting for a customer, and Sales do not read this.
     *
     * @param user who asks; the endpoint has checked the grant and the back office, nothing more is asked of them
     * @throws BusinessException 404 {@code NOT_FOUND} for no such order
     */
    @Transactional(readOnly = true)
    public Margin margin(CurrentUser user, UUID orderId) {
        Order order = orders.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        UUID quoteId = quotes.quoteConvertedInto(orderId).orElse(null);
        QuoteShippingEstimateService.SentBudget kept = quoteId == null ? null
                : estimates.sentBudget(quoteId).orElse(null);
        return margin(order, quoteId, kept);
    }

    /**
     * The figures of one order from what was read for it - the endpoint above reads one order, the freight P&L report
     * (owner decision 2026-12-04) a page of them in a fixed number of statements; both answer from here.
     *
     * @param quoteId the standard quote the order was converted from; null for none
     * @param kept    that quote's newest SENT budget; null for none
     */
    static Margin margin(Order order, UUID quoteId, QuoteShippingEstimateService.SentBudget kept) {
        UUID orderId = order.id().value();
        BigDecimal charged = order.fees().stream().filter(fee -> fee.kind() == FeeKind.SHIPPING_FEE)
                .map(fee -> fee.amount().amount()).reduce(BigDecimal.ZERO, BigDecimal::add);
        QuoteShippingEstimateService.Budget sent = kept == null ? null : kept.budget();
        int batchCount = sent != null ? sent.batches().size() : order.lines().stream()
                .filter(line -> line.batchCartons() != null).mapToInt(line -> line.batchCartons().size()).max()
                .orElse(0);
        List<BatchMargin> batches = new ArrayList<>();
        BigDecimal cost = null;
        for (int k = 0; k < batchCount; k++) {
            BigDecimal batchCharged = chargedIn(order.lines(), k);
            BigDecimal batchCost = sent == null || k >= sent.batches().size() ? null
                    : sent.batches().get(k).costExclVat();
            BigDecimal batchBudget = batchCost == null ? null
                    : FreightBudgetMath.budget(batchCost, sent.contingencyPercent());
            BigDecimal distanceFee = sent == null || sent.distanceFreight() == null
                    || k >= sent.distanceFreight().batches().size() ? null
                    : sent.distanceFreight().batches().get(k).fee();
            batches.add(new BatchMargin(k + 1, batchCharged, batchCost, batchBudget, distanceFee,
                    FreightBudgetMath.difference(batchCharged, batchBudget)));
            if (batchCost != null) {
                cost = cost == null ? batchCost : cost.add(batchCost);
            }
        }
        BigDecimal budget = sent == null ? null : sent.budget();
        return new Margin(orderId, order.orderNumber().value(), quoteId,
                kept == null ? null : kept.revision(),
                sent == null ? null : sent.status(), sent == null ? null : sent.notPricedReason(),
                sent == null ? null : sent.contingencyPercent(), charged,
                sent == null ? null : sent.estimatedCost(), budget,
                sent == null || sent.distanceFreight() == null ? null : sent.distanceFreight().fee(),
                FreightBudgetMath.difference(charged, budget), FreightBudgetMath.differencePercent(charged, budget),
                List.copyOf(batches));
    }

    private static BigDecimal chargedIn(List<OrderLine> lines, int k) {
        BigDecimal charged = null;
        for (OrderLine line : lines) {
            if (line.shippingSurchargePerCarton() == null || line.batchCartons() == null
                    || k >= line.batchCartons().size()) {
                continue;
            }
            BigDecimal part = line.shippingSurchargePerCarton().multiply(BigDecimal.valueOf(line.batchCartons().get(k)));
            charged = charged == null ? part : charged.add(part);
        }
        return charged;
    }
}
