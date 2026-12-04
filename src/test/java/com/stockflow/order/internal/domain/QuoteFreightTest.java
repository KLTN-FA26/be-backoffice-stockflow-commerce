package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.FeeKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The quote's shipping (shipping fee plan 2026-12-01): what a send needs (VC-2, VC-7, VC-9, VC-10), the fee line the
 * surcharges make (VC-1), the budget per carton kept at the send (VC-11).
 */
class QuoteFreightTest {

    private static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");
    private static final Instant VALID_UNTIL = NOW.plus(Duration.ofDays(14));
    private static final List<PriceTier> TIERS = List.of(new PriceTier(10, Money.vnd(2000)));
    private final UUID sales = UUID.randomUUID();

    private static QuoteLine line(int lineNo, String sku, int cartons, List<Integer> batches, String surcharge) {
        return QuoteLine.carton(UUID.randomUUID(), lineNo, new Sku(sku), UUID.randomUUID(), 50, cartons, TIERS, null,
                null, "STANDARD", BigDecimal.TEN, batches, surcharge == null ? null : new BigDecimal(surcharge), null);
    }

    private static QuoteFee shipping(long amount) {
        return new QuoteFee(UUID.randomUUID(), FeeKind.SHIPPING_FEE, null, Money.vnd(amount), "STANDARD",
                BigDecimal.TEN);
    }

    private static Quote.Offer offer(List<QuoteLine> lines, List<QuoteFee> fees, Integer batches,
                                     QuoteDeliveryAddress address, UUID warehouse) {
        return new Quote.Offer(VALID_UNTIL, null, null, lines, fees, batches,
                address == null ? null : address.provinceCode(), address == null ? null : address.provinceName(),
                address, warehouse);
    }

    private static Quote draft(Quote.Offer offer) {
        return Quote.draft(UUID.randomUUID(), "QT-20261201-0001", UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), offer);
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    @Test
    @DisplayName("send needs, in this order: the delivery address (VC-7), the origin warehouse (VC-9), every line's "
            + "surcharge (VC-2) - and refuses before anything changes")
    void sendNeedsAddressWarehouseAndSurcharges() {
        UUID warehouse = UUID.randomUUID();
        Quote none = draft(offer(List.of(line(1, "LY12-ACME-01", 20, List.of(20), null)), List.of(), 1, null, null));
        assertThatThrownBy(() -> none.send(sales, NOW)).extracting(QuoteFreightTest::code)
                .isEqualTo(ErrorCode.QUOTE_DELIVERY_ADDRESS_REQUIRED);
        Quote noWarehouse = draft(offer(List.of(line(1, "LY12-ACME-01", 20, List.of(20), null)), List.of(), 1,
                DeliverableOffers.address(), null));
        assertThatThrownBy(() -> noWarehouse.send(sales, NOW)).extracting(QuoteFreightTest::code)
                .isEqualTo(ErrorCode.QUOTE_ORIGIN_WAREHOUSE_REQUIRED);
        Quote noSurcharge = draft(offer(List.of(line(1, "LY12-ACME-01", 20, List.of(20), "100"),
                        line(2, "LY16-ACME-01", 20, List.of(20), null)), List.of(shipping(2000)), 1,
                DeliverableOffers.address(), warehouse));
        assertThatThrownBy(() -> noSurcharge.send(sales, NOW)).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.QUOTE_SHIPPING_SURCHARGE_MISSING);
            assertThat(e.fieldErrors().getFirst().field()).isEqualTo("lines[1].shippingSurchargePerCarton");
        });
        assertThatThrownBy(() -> noSurcharge.submitForPriceReview(sales, NOW)).extracting(QuoteFreightTest::code)
                .isEqualTo(ErrorCode.QUOTE_SHIPPING_SURCHARGE_MISSING);
        assertThat(List.of(none, noWarehouse, noSurcharge)).allSatisfy(q -> {
            assertThat(q.status()).isEqualTo(QuoteStatus.DRAFT);
            assertThat(q.priceReviewPending()).isFalse();
        });

        Quote ready = draft(offer(List.of(line(1, "LY12-ACME-01", 20, List.of(20), "0")), List.of(), 1,
                DeliverableOffers.address(), warehouse));
        ready.send(sales, NOW);
        assertThat(ready.status()).isEqualTo(QuoteStatus.SENT);
    }

    @Test
    @DisplayName("a draft of the old form - a typed shipping fee, no surcharge - is kept, and refused at send (O-13)")
    void aTypedFeeWithoutSurchargesIsADraftOfTheOldForm() {
        Quote old = draft(offer(List.of(line(1, "LY12-ACME-01", 20, List.of(20), null)), List.of(shipping(300_000)), 1,
                DeliverableOffers.address(), UUID.randomUUID()));
        assertThat(old.offer().shippingFeeDerived()).isFalse();
        assertThat(old.offer().derivedShippingFee()).isNull();
        assertThatThrownBy(() -> old.send(sales, NOW)).extracting(QuoteFreightTest::code)
                .isEqualTo(ErrorCode.QUOTE_SHIPPING_SURCHARGE_MISSING);
    }

    @Test
    @DisplayName("VC-1: once a line carries a surcharge the fee line is the sum of surcharge x cartons - present above 0, "
            + "absent at 0 - and nothing else")
    void theFeeLineIsTheSurcharges() {
        List<QuoteLine> lines = List.of(line(1, "LY12-ACME-01", 20, List.of(20), "1500"),
                line(2, "LY16-ACME-01", 10, List.of(10), "0"));
        Quote.Offer offer = offer(lines, List.of(shipping(30_000)), 1, null, null);
        assertThat(offer.shippingFeeDerived()).isTrue();
        assertThat(offer.derivedShippingFee()).isEqualByComparingTo("30000");
        assertThatThrownBy(() -> offer(lines, List.of(shipping(30_001)), 1, null, null))
                .extracting(QuoteFreightTest::code).isEqualTo(ErrorCode.QUOTE_SHIPPING_FEE_DERIVED);
        assertThatThrownBy(() -> offer(lines, List.of(), 1, null, null)).as("the fee is missing")
                .extracting(QuoteFreightTest::code).isEqualTo(ErrorCode.QUOTE_SHIPPING_FEE_DERIVED);
        List<QuoteLine> free = List.of(line(1, "LY12-ACME-01", 20, List.of(20), "0"));
        assertThat(offer(free, List.of(), 1, null, null).fees()).isEmpty();
        assertThatThrownBy(() -> offer(free, List.of(shipping(1)), 1, null, null))
                .extracting(QuoteFreightTest::code).isEqualTo(ErrorCode.QUOTE_SHIPPING_FEE_DERIVED);
    }

    @Test
    @DisplayName("a surcharge is whole VND 0..10 000 000 (O-21)")
    void surchargeBounds() {
        for (String bad : List.of("-1", "0.5", "10000001")) {
            assertThatThrownBy(() -> line(1, "LY12-ACME-01", 20, null, bad)).extracting(QuoteFreightTest::code)
                    .isEqualTo(ErrorCode.VALIDATION_FAILED);
        }
        assertThat(line(1, "LY12-ACME-01", 20, null, "10000000.0000").shippingSurchargePerCarton())
                .isEqualByComparingTo("10000000");
    }

    @Test
    @DisplayName("VC-10: the offer holds every line to one figure per planned batch and no batch empty")
    void theOfferHoldsTheBatches() {
        assertThatThrownBy(() -> offer(List.of(line(1, "LY12-ACME-01", 20, List.of(10, 10), "0")), List.of(), 3, null,
                null)).isInstanceOfSatisfying(BusinessException.class, e ->
                assertThat(e.fieldErrors().getFirst().field()).isEqualTo("lines[0].batchCartons"));
        assertThatThrownBy(() -> offer(List.of(line(1, "LY12-ACME-01", 20, List.of(20, 0), "0"),
                line(2, "LY16-ACME-01", 10, List.of(10, 0), "0")), List.of(), 2, null, null))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.fieldErrors().getFirst().field()).isEqualTo("batches[1]"));
    }

    @Test
    @DisplayName("VC-7: with an address the province is the address's")
    void theProvinceIsTheAddresss() {
        QuoteDeliveryAddress address = DeliverableOffers.address();
        assertThatThrownBy(() -> new Quote.Offer(VALID_UNTIL, null, null,
                List.of(line(1, "LY12-ACME-01", 20, List.of(20), "0")), List.of(), 1, "01", "Ha Noi", address, null))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.fieldErrors().getFirst().field())
                        .isEqualTo("deliveryProvinceCode"));
        assertThatThrownBy(() -> new QuoteDeliveryAddress(null, "A", " ", "12 Le Loi", null, "1", "W", "79", "P",
                "VN", null, null)).extracting(QuoteFreightTest::code)
                .isEqualTo(ErrorCode.QUOTE_DELIVERY_ADDRESS_INCOMPLETE);
        assertThat(address.addressLine()).isEqualTo("12 Le Loi, Phuong Ben Nghe, Thanh pho Ho Chi Minh");
    }

    @Test
    @DisplayName("VC-11: the budget per carton is written on the lines as the quote is sent, never on a draft")
    void budgetsAreRecordedAtTheSend() {
        Quote quote = draft(DeliverableOffers.of(new Quote.Offer(VALID_UNTIL, null,
                List.of(line(1, "LY12-ACME-01", 20, null, null), line(2, "LY16-ACME-01", 10, null, null)))));
        UUID first = quote.offer().lines().get(0).id();
        assertThatThrownBy(() -> quote.recordFreightBudgets(Map.of(first, BigDecimal.ONE)))
                .isInstanceOf(IllegalStateException.class);
        quote.send(sales, NOW);
        quote.recordFreightBudgets(Map.of(first, new BigDecimal("7333.33333")));
        assertThat(quote.offer().lines().get(0).freightBudgetPerCarton()).isEqualTo(new BigDecimal("7333.3333"));
        assertThat(quote.offer().lines().get(1).freightBudgetPerCarton()).as("not measured: none").isNull();
    }
}
