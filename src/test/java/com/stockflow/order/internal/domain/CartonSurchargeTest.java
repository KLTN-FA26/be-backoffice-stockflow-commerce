package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.FeeKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pricing plan 2026-12-03 section 4: a surcharge per carton with the reason the customer reads, and the
 * CARTON_SURCHARGE fee line it makes - surcharge x cartons, at the goods line's VAT - on the quote and on the order.
 */
class CartonSurchargeTest {

    private static final Instant VALID_UNTIL = Instant.parse("2026-12-20T03:00:00Z");
    private static final List<PriceTier> TIERS = List.of(new PriceTier(10, Money.vnd(2000)));

    private static QuoteLine line(int lineNo, String sku, int cartons, CartonSurcharge surcharge) {
        return QuoteLine.carton(UUID.randomUUID(), lineNo, new Sku(sku), UUID.randomUUID(), 50, cartons, TIERS, null,
                null, "REDUCED", new BigDecimal("8"), null, null, null).withCartonSurcharge(surcharge);
    }

    private static Quote.Offer offer(List<QuoteLine> lines, List<QuoteFee> fees) {
        return new Quote.Offer(VALID_UNTIL, null, null, lines, fees, null, null, null, null, null);
    }

    @Test
    @DisplayName("an amount and a reason, both or neither: whole VND 1..10 000 000 and 1..200 characters, stripped")
    void bothOrNeither() {
        assertThat(CartonSurcharge.ofNullable(null, null)).isNull();
        assertThat(CartonSurcharge.ofNullable(null, "  ")).isNull();
        CartonSurcharge surcharge = CartonSurcharge.ofNullable(new BigDecimal("5000.00"), "  Small run ");
        assertThat(surcharge.perCarton()).isEqualByComparingTo("5000");
        assertThat(surcharge.reason()).isEqualTo("Small run");
        assertThat(surcharge.of(20)).isEqualByComparingTo("100000");
        assertThatThrownBy(() -> CartonSurcharge.ofNullable(null, "Small run"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThatThrownBy(() -> CartonSurcharge.ofNullable(new BigDecimal("5000"), " "))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> new CartonSurcharge(BigDecimal.ZERO, "x")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> new CartonSurcharge(new BigDecimal("0.5"), "x")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> new CartonSurcharge(new BigDecimal("10000001"), "x"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> new CartonSurcharge(BigDecimal.ONE, "x".repeat(201)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("the quote's fee line per surcharged SKU is surcharge x cartons at the line's class and rate")
    void derivedFeeOnTheQuote() {
        QuoteLine surcharged = line(1, "LY12-ACME-01", 20, new CartonSurcharge(new BigDecimal("5000"), "Small run"));
        QuoteLine plain = line(2, "LY16-ACME-01", 30, null);
        List<QuoteFee> fees = Quote.Offer.derivedCartonSurcharges(List.of(surcharged, plain));
        assertThat(fees).singleElement().satisfies(fee -> {
            assertThat(fee.kind()).isEqualTo(FeeKind.CARTON_SURCHARGE);
            assertThat(fee.sku().code()).isEqualTo("LY12-ACME-01");
            assertThat(fee.amount().amount()).isEqualByComparingTo("100000");
            assertThat(fee.taxClass()).isEqualTo("REDUCED");
            assertThat(fee.taxRate()).isEqualByComparingTo("8");
        });
        assertThat(offer(List.of(surcharged, plain), fees).fees()).hasSize(1);
    }

    @Test
    @DisplayName("an offer whose CARTON_SURCHARGE is not its lines' is refused: missing, another amount, a typed one")
    void offerRefusesAFeeThatIsNotTheLines() {
        QuoteLine surcharged = line(1, "LY12-ACME-01", 20, new CartonSurcharge(new BigDecimal("5000"), "Small run"));
        assertThatThrownBy(() -> offer(List.of(surcharged), List.of())).isInstanceOf(IllegalArgumentException.class);
        QuoteFee wrong = new QuoteFee(UUID.randomUUID(), FeeKind.CARTON_SURCHARGE, new Sku("LY12-ACME-01"),
                Money.vnd(99000), "REDUCED", new BigDecimal("8"));
        assertThatThrownBy(() -> offer(List.of(surcharged), List.of(wrong))).isInstanceOf(BusinessException.class);
        QuoteFee none = new QuoteFee(UUID.randomUUID(), FeeKind.CARTON_SURCHARGE, new Sku("LY16-ACME-01"),
                Money.vnd(1000), "REDUCED", new BigDecimal("8"));
        assertThatThrownBy(() -> offer(List.of(line(1, "LY16-ACME-01", 20, null)), List.of(none)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("only a carton line carries a surcharge, set once")
    void onlyCartonLines() {
        QuoteLine surcharged = line(1, "LY12-ACME-01", 20, new CartonSurcharge(new BigDecimal("5000"), "Small run"));
        assertThat(surcharged.cartonSurchargeAmount()).isEqualByComparingTo("100000");
        OrderLine units = Order.line(UUID.randomUUID(), new Sku("LY-A"), 1000, Money.vnd(2_000), null);
        assertThatThrownBy(() -> units.withCartonSurcharge(new CartonSurcharge(BigDecimal.TEN, "x")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("an order's CARTON_SURCHARGE fees are its lines' surcharges, at the line's rate")
    void orderFeesAreTheLines() {
        OrderLine line = Order.line(UUID.randomUUID(), new Sku("LY12-ACME-01"), 1000, Money.vnd(2_000), null)
                .withCartons(UUID.randomUUID(), 20, 50)
                .withCartonSurcharge(new CartonSurcharge(new BigDecimal("5000"), "Small run"));
        line.withTax(new BigDecimal("8"));
        OrderFee right = OrderFee.of(UUID.randomUUID(), FeeKind.CARTON_SURCHARGE, new Sku("LY12-ACME-01"),
                Money.vnd(100000), new BigDecimal("8"));
        Order.requireCartonSurcharges(List.of(line), List.of(right));
        OrderFee wrongRate = OrderFee.of(UUID.randomUUID(), FeeKind.CARTON_SURCHARGE, new Sku("LY12-ACME-01"),
                Money.vnd(100000), BigDecimal.TEN);
        assertThatThrownBy(() -> Order.requireCartonSurcharges(List.of(line), List.of(wrongRate)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Order.requireCartonSurcharges(List.of(line), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
