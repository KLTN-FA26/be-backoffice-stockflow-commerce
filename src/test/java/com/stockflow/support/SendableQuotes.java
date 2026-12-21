package com.stockflow.support;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerAddressSummary;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.internal.service.QuoteShippingFeeEstimateService;
import com.stockflow.order.internal.service.Quotes;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Makes a draft quote sendable as the shipping fee plan of 2026-12-01 wants it, for the integration tests that are about
 * something else: a delivery address of the customer's (VC-7, added to its book when it has none of the test's), the
 * demo HCM warehouse as the origin (VC-9), every line's surcharge (VC-2) and a shipping fee estimated for exactly
 * that offer (VC-14). A shipping fee the draft typed becomes the first line's surcharge when it divides evenly, else a surcharge of
 * 0 on every line and no fee.
 *
 * <p>Through the services, as Sales would: an edit, then {@code POST /quote-shipping-estimates/budget}'s service, which
 * since 2026-12-05 prices by distance band x m3 only (no vehicle budget).</p>
 */
public final class SendableQuotes {

    /** The province of the address added: Ho Chi Minh City, as the demo HCM warehouse. */
    public static final String PROVINCE = "79";

    private final Quotes quotes;
    private final QuoteShippingFeeEstimateService budgets;
    private final CustomerService customers;
    /** What gives a SKU a cost sheet when the send asks for one (B2.3); null: never, the refusal stands. */
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final jakarta.persistence.EntityManager em;

    public SendableQuotes(Quotes quotes, QuoteShippingFeeEstimateService budgets, CustomerService customers) {
        this(quotes, budgets, customers, null, null, null);
    }

    /**
     * Also covers a SKU without a cost when the send is refused for it ({@code QUOTE_PRICING_NOT_READY}, B2.3): a cost
     * sheet of {@link CostSheetRows} at two thirds of the lowest price the quote asks for the SKU, rounded down - as the
     * demo costs are (V20270420000500) - so the prices stand above the suggested price and the quote is sent without the
     * Sales Manager; 1,000 VND a unit for a SKU the quote does not price.
     */
    public SendableQuotes(Quotes quotes, QuoteShippingFeeEstimateService budgets, CustomerService customers,
                          org.springframework.jdbc.core.JdbcTemplate jdbc,
                          org.springframework.transaction.support.TransactionTemplate tx,
                          jakarta.persistence.EntityManager em) {
        this.quotes = quotes;
        this.budgets = budgets;
        this.customers = customers;
        this.jdbc = jdbc;
        this.tx = tx;
        this.em = em;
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
        return send(user, quoteId, version, true);
    }

    private Quotes.QuoteView send(CurrentUser user, UUID quoteId, long version, boolean mayCover) {
        // Sent as given first: every other refusal comes before the shipping's (HOP-DONG-API §3.3 Q5), so a test of one
        // gets it with the quote untouched; only a refusal of the shipping makes it ready and sends again.
        try {
            return quotes.send(user, quoteId, version);
        } catch (com.stockflow.common.error.BusinessException refused) {
            if (refused.errorCode() == com.stockflow.common.error.ErrorCode.QUOTE_PRICING_NOT_READY && jdbc != null
                    && mayCover) {
                cover(quotes.get(user, quoteId));
                return send(user, quoteId, version, false);
            }
            if (!FREIGHT.contains(refused.errorCode())) {
                throw refused;
            }
        }
        return quotes.send(user, quoteId, prepare(user, quotes.get(user, quoteId)).version());
    }

    /** A cost sheet for every SKU of the quote without one in force (B2.3). */
    private void cover(Quotes.QuoteView quote) {
        java.util.Map<String, BigDecimal> lowest = new java.util.TreeMap<>();
        for (Quotes.LineView line : quote.lines()) {
            BigDecimal price = line.tiers().stream().map(Quotes.Tier::unitPrice).min(BigDecimal::compareTo)
                    .orElse(BigDecimal.valueOf(CostSheetRows.UNIT_COST * 3 / 2));
            lowest.merge(line.sku(), price, BigDecimal::min);
        }
        lowest.forEach((sku, price) -> {
            Integer covered = jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ? AND "
                    + "status = 'ACTIVE' AND valid_until >= (NOW() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date",
                    Integer.class, sku);
            if (covered == null || covered == 0) {
                long cost = Math.max(1, price.multiply(BigDecimal.valueOf(2))
                        .divide(BigDecimal.valueOf(3), 0, java.math.RoundingMode.FLOOR).longValue());
                CostSheetRows.cover(jdbc, tx, em, sku, cost);
            }
        });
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
        budgets.estimate(sales, new QuoteShippingFeeEstimateService.Request(quote.id(), null, quote.originWarehouseId(),
                quote.deliveryAddressId(), quote.deliveryAddress() == null ? quote.deliveryProvinceCode() : null,
                quote.plannedDeliveryBatches() == null ? 1 : quote.plannedDeliveryBatches(),
                quote.lines().stream().map(l -> new QuoteShippingFeeEstimateService.RequestLine(l.sku(), l.cartons(),
                        l.batchCartons())).toList()));
    }
}
