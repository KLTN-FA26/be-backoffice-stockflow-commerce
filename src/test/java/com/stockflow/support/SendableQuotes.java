package com.stockflow.support;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerAddressSummary;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.internal.service.QuoteShippingBudgetService;
import com.stockflow.order.internal.service.Quotes;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Makes a draft quote sendable as the shipping fee plan of 2026-12-01 wants it, for the integration tests that are about
 * something else: a delivery address of the customer's (VC-7, added to its book when it has none of the test's), the
 * demo HCM warehouse as the origin (VC-9), every line's surcharge (VC-2) and a budget estimated for exactly that offer
 * (VC-14). A shipping fee the draft typed becomes the first line's surcharge when it divides evenly, else a surcharge of
 * 0 on every line and no fee.
 *
 * <p>Through the services, as Sales would: an edit, then {@code POST /quote-shipping-estimates/budget}'s service. The
 * budget is the real planner's on the demo vehicle types, with no API carrier in the test database: rental prices.</p>
 */
public final class SendableQuotes {

    /** The province of the address added: Ho Chi Minh City, as the demo HCM warehouse. */
    public static final String PROVINCE = "79";

    private final Quotes quotes;
    private final QuoteShippingBudgetService budgets;
    private final CustomerService customers;

    public SendableQuotes(Quotes quotes, QuoteShippingBudgetService budgets, CustomerService customers) {
        this.quotes = quotes;
        this.budgets = budgets;
        this.customers = customers;
    }

    /** The customer's SHIPPING address this helper uses, added once. */
    public UUID addressOf(UUID customerId) {
        return customers.listAddresses(customerId, null, true).stream()
                .filter(a -> "SHIPPING".equals(a.type()) && "Kho nhan hang (test)".equals(a.recipientName()))
                .map(CustomerAddressSummary::addressId).findFirst()
                .orElseGet(() -> customers.addAddress(customerId, null, true, new SaveAddressCommand("SHIPPING",
                        "Kho nhan hang (test)", "0901234567", "12 Le Loi", null, "26734", "Phuong Ben Nghe", PROVINCE,
                        "Thanh pho Ho Chi Minh", "VN", null, false, null)).addressId());
    }

    /**
     * The draft, edited to carry the address, the warehouse and the surcharges, and estimated: send it with the
     * version returned.
     */
    public Quotes.QuoteView ready(CurrentUser sales, Quotes.QuoteView draft) {
        UUID address = addressOf(draft.customerId());
        BigDecimal typed = draft.fees().stream().filter(f -> f.kind() == FeeKind.SHIPPING_FEE && f.amount() != null)
                .map(Quotes.FeeView::amount).findFirst().orElse(null);
        List<Quotes.Line> lines = new ArrayList<>();
        for (int i = 0; i < draft.lines().size(); i++) {
            Quotes.LineView line = draft.lines().get(i);
            BigDecimal surcharge = BigDecimal.ZERO;
            if (i == 0 && typed != null && typed.remainder(BigDecimal.valueOf(line.cartons())).signum() == 0) {
                surcharge = typed.divide(BigDecimal.valueOf(line.cartons()));
            }
            lines.add(new Quotes.Line(line.sku(), line.cartons(), line.tiers(), false, line.batchCartons(), surcharge));
        }
        List<Quotes.Fee> fees = draft.fees().stream().filter(f -> f.kind() != FeeKind.SHIPPING_FEE)
                .map(f -> new Quotes.Fee(f.kind(), f.sku(), f.amount())).toList();
        Quotes.QuoteView edited = quotes.edit(sales, draft.id(), draft.version(), new Quotes.Draft(draft.validUntil(),
                draft.terms(), lines, draft.requestedDeliveryDate(), fees, draft.plannedDeliveryBatches(), null, null,
                address, DemoData.WAREHOUSE_HCM));
        estimate(sales, edited);
        return edited;
    }

    /**
     * {@code Quotes.send}, making the draft sendable ({@link #prepare}) only when the send was refused for its shipping
     * - so a call meant to be refused for something else (a version, a state, a price, a fee, a caller) still is, with
     * the quote untouched.
     */
    public Quotes.QuoteView send(CurrentUser user, UUID quoteId, long version) {
        // Sent as given first: every other refusal comes before the shipping's (HOP-DONG-API §3.3 Q5), so a test of one
        // gets it with the quote untouched; only a refusal of the shipping makes it ready and sends again.
        try {
            return quotes.send(user, quoteId, version);
        } catch (com.stockflow.common.error.BusinessException refused) {
            if (!FREIGHT.contains(refused.errorCode())) {
                throw refused;
            }
        }
        return quotes.send(user, quoteId, prepare(user, quotes.get(user, quoteId)).version());
    }

    /** The refusals of a send that are about its shipping (VC-2, VC-7, VC-9, VC-14). */
    private static final java.util.Set<com.stockflow.common.error.ErrorCode> FREIGHT = java.util.EnumSet.of(
            com.stockflow.common.error.ErrorCode.QUOTE_DELIVERY_ADDRESS_REQUIRED,
            com.stockflow.common.error.ErrorCode.QUOTE_ORIGIN_WAREHOUSE_REQUIRED,
            com.stockflow.common.error.ErrorCode.QUOTE_SHIPPING_SURCHARGE_MISSING,
            com.stockflow.common.error.ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE);

    /**
     * The draft with what a send needs: {@link #ready} when it has no address, warehouse or surcharges yet, else a
     * fresh budget estimate when the newest one is not of the offer as it stands. Returns the quote as it now is.
     */
    public Quotes.QuoteView prepare(CurrentUser user, Quotes.QuoteView draft) {
        if (draft.deliveryAddress() == null || draft.originWarehouseId() == null || !draft.shippingFeeDerived()) {
            ready(user, draft);
        } else if (draft.freight() == null || !draft.freight().matchesOffer()) {
            estimate(user, draft);
        }
        return quotes.get(user, draft.id());
    }

    /** Estimates the budget of the quote as it stands now (its address, warehouse, batches and lines). */
    public void estimate(CurrentUser sales, Quotes.QuoteView quote) {
        budgets.estimate(sales, new QuoteShippingBudgetService.Request(quote.id(), null, quote.originWarehouseId(),
                quote.deliveryAddressId(), quote.deliveryAddress() == null ? quote.deliveryProvinceCode() : null,
                quote.plannedDeliveryBatches() == null ? 1 : quote.plannedDeliveryBatches(),
                quote.lines().stream().map(l -> new QuoteShippingBudgetService.RequestLine(l.sku(), l.cartons(),
                        l.batchCartons())).toList()));
    }
}
