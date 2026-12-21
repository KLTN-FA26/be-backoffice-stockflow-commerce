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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The quote's shipping (shipping fee plan 2026-12-01) as the quote rework of 18/12 left it (ADR-0022): a quote of
 * before is refused at send (D9 - the freight is in the request's unit cost now), the fee line the surcharges of such a
 * draft make (VC-1), the batches (VC-10) and the delivery address (VC-7).
 */
class QuoteFreightTest {

    private static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");
    private static final Instant VALID_UNTIL = NOW.plus(Duration.ofDays(14));
    private static final List<PriceTier> TIERS = List.of(new PriceTier(10, Money.vnd(2000)));
    private final UUID sales = UUID.randomUUID();

    private static QuoteLine line(int lineNo, String sku, int cartons, List<Integer> batches, String surcharge) {
        return QuoteLine.carton(UUID.randomUUID(), lineNo, new Sku(sku), UUID.randomUUID(), 50, cartons, TIERS, null,
                null, "STANDARD", BigDecimal.TEN, batches, surcharge == null ? null : new BigDecimal(surcharge));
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
    @DisplayName("D9 (quote rework 18/12): a quote drawn up before quotes came from pricing requests - with an address, "
            + "a warehouse, a typed shipping fee or none - is kept, and refused at send, before anything changes")
    void aQuoteOfBeforeIsRefusedAtSend() {
        UUID warehouse = UUID.randomUUID();
        Quote none = draft(offer(List.of(line(1, "LY12-ACME-01", 20, List.of(20), null)), List.of(), 1, null, null));
        Quote typedFee = draft(offer(List.of(line(1, "LY12-ACME-01", 20, List.of(20), null)),
                List.of(shipping(300_000)), 1, DeliverableOffers.address(), warehouse));
        Quote surcharged = draft(offer(List.of(line(1, "LY12-ACME-01", 20, List.of(20), "0")), List.of(), 1,
                DeliverableOffers.address(), warehouse));
        assertThat(typedFee.offer().shippingFeeDerived()).isFalse();
        for (Quote old : List.of(none, typedFee, surcharged)) {
            assertThatThrownBy(() -> old.send(sales, NOW)).extracting(QuoteFreightTest::code)
                    .isEqualTo(ErrorCode.PRICING_REQUEST_NOT_COSTED);
            assertThatThrownBy(() -> old.submitForPriceReview(sales, NOW)).extracting(QuoteFreightTest::code)
                    .isEqualTo(ErrorCode.PRICING_REQUEST_NOT_COSTED);
            assertThat(old.status()).isEqualTo(QuoteStatus.DRAFT);
            assertThat(old.priceReviewPending()).isFalse();
        }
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
}
