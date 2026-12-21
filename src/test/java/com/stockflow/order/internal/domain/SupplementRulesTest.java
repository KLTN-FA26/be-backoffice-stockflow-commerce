package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Flow audit 2026-12-03 §6: when a supplementary quote may amend an order, and what its lines do to the order. */
class SupplementRulesTest {

    private static final Instant NOW = Instant.parse("2026-12-03T03:00:00Z");
    private static final UUID SALES = UUID.randomUUID();

    private static OrderLine line(String sku, int cartons) {
        return Order.line(UUID.randomUUID(), new Sku(sku), cartons * 50, Money.vnd(2_000), null)
                .withTax(BigDecimal.TEN).withCartons(UUID.randomUUID(), cartons, 50)
                .withShippingPlan(List.of(cartons), new BigDecimal("10000"));
    }

    private static Order order(OrderLine... lines) {
        return Order.draft(OrderNumber.of(LocalDate.of(2026, 12, 3), 7), UUID.randomUUID(), UUID.randomUUID(),
                List.of(lines), NOW);
    }

    private static String reason(Throwable e) {
        return (String) ((BusinessException) e).details().get("reason");
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    @Test
    @DisplayName("a DRAFT order, or one whose contract waits for the customer, takes a supplement")
    void amendableWhileNobodySigned() {
        Order draft = order(line("LY-A", 20));
        assertThat(SupplementRules.refusal(draft, null)).isNull();
        assertThat(SupplementRules.refusal(draft, SalesContractStatus.DRAFT)).isNull();
        assertThat(SupplementRules.refusal(draft, SalesContractStatus.CANCELLED)).isNull();
        draft.sendContract(SALES, NOW);
        assertThat(SupplementRules.refusal(draft, SalesContractStatus.SENT)).isNull();
    }

    @Test
    @DisplayName("refused once the customer or the company signed, and for an order past its contract")
    void refusedOnceSigned() {
        Order waiting = order(line("LY-A", 20));
        waiting.sendContract(SALES, NOW);
        assertThat(SupplementRules.refusal(waiting, SalesContractStatus.CUSTOMER_SIGNED))
                .isEqualTo(SupplementRules.CONTRACT_CUSTOMER_SIGNED);
        assertThat(SupplementRules.refusal(waiting, SalesContractStatus.SIGNED))
                .isEqualTo(SupplementRules.CONTRACT_SIGNED);
        assertThatThrownBy(() -> SupplementRules.requireAmendable(waiting, SalesContractStatus.SIGNED))
                .satisfies(e -> {
                    assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_SUPPLEMENT_NOT_ALLOWED);
                    assertThat(reason(e)).isEqualTo(SupplementRules.CONTRACT_SIGNED);
                });
        Order signed = order(line("LY-A", 20));
        signed.sendContract(SALES, NOW);
        signed.contractSigned(false, false, SALES, NOW);
        assertThat(SupplementRules.refusal(signed, null)).isEqualTo(SupplementRules.ORDER_NOT_DRAFT);
    }

    @Test
    @DisplayName("refused for a line holding stock, or one not in cartons; a line with no surcharge is fine (owner "
            + "decision 18/12/2026: the unit price includes delivery)")
    void refusedForHeldOrUnplannedLines() {
        OrderLine held = line("LY-A", 20);
        Order holding = order(held);
        holding.attachReservations(held.id(), List.of(UUID.randomUUID()));
        assertThat(SupplementRules.refusal(holding, null)).isEqualTo(SupplementRules.ORDER_NOT_DRAFT);
        Order unsurcharged = order(Order.line(UUID.randomUUID(), new Sku("LY-B"), 1000, Money.vnd(2_000), null)
                .withCartons(UUID.randomUUID(), 20, 50));
        assertThat(SupplementRules.refusal(unsurcharged, null)).isNull();
        Order loose = order(Order.line(UUID.randomUUID(), new Sku("LY-C"), 1000, Money.vnd(2_000), null));
        assertThat(SupplementRules.refusal(loose, null)).isEqualTo(SupplementRules.ORDER_WITHOUT_SHIPPING_PLAN);
    }

    @Test
    @DisplayName("a line naming an order line changes it; one naming none adds a SKU; the rest are kept or removed")
    void plansAddChangeRemove() {
        OrderLine a = line("LY-A", 20);
        OrderLine b = line("LY-B", 10);
        OrderLine c = line("LY-C", 5);
        SupplementRules.Plan plan = SupplementRules.plan("QT-1-BS1", List.of(a, b, c), List.of(
                new SupplementRules.Asked("ly-a", a.id()), new SupplementRules.Asked("LY-D", null)), Set.of(c.id()));
        assertThat(plan.amended()).containsExactly(a, null);
        assertThat(plan.kept()).containsExactly(b);
        assertThat(plan.removed()).containsExactly(c);
    }

    @Test
    @DisplayName("each way a line can be wrong is refused by name")
    void refusesInvalidLines() {
        OrderLine a = line("LY-A", 20);
        OrderLine b = line("LY-B", 10);
        List<OrderLine> lines = List.of(a, b);
        assertThatThrownBy(() -> SupplementRules.plan("QT-1-BS1", lines,
                List.of(new SupplementRules.Asked("LY-A", null)), Set.of()))
                .satisfies(e -> assertThat(reason(e)).isEqualTo(SupplementRules.USE_CHANGE));
        assertThatThrownBy(() -> SupplementRules.plan("QT-1-BS1", lines,
                List.of(new SupplementRules.Asked("LY-A", a.id())), Set.of(a.id())))
                .satisfies(e -> assertThat(reason(e)).isEqualTo(SupplementRules.CHANGE_AND_REMOVE));
        assertThatThrownBy(() -> SupplementRules.plan("QT-1-BS1", lines,
                List.of(new SupplementRules.Asked("LY-A", UUID.randomUUID())), Set.of()))
                .satisfies(e -> assertThat(reason(e)).isEqualTo(SupplementRules.NOT_ON_ORDER));
        assertThatThrownBy(() -> SupplementRules.plan("QT-1-BS1", lines, List.of(), Set.of(UUID.randomUUID())))
                .satisfies(e -> assertThat(reason(e)).isEqualTo(SupplementRules.NOT_ON_ORDER));
        assertThatThrownBy(() -> SupplementRules.plan("QT-1-BS1", lines,
                List.of(new SupplementRules.Asked("LY-B", a.id())), Set.of()))
                .satisfies(e -> assertThat(reason(e)).isEqualTo(SupplementRules.SKU_OF_OTHER_LINE));
        assertThatThrownBy(() -> SupplementRules.plan("QT-1-BS1", lines, List.of(
                new SupplementRules.Asked("LY-A", a.id()), new SupplementRules.Asked("LY-A", a.id())), Set.of()))
                .satisfies(e -> assertThat(reason(e)).isEqualTo(SupplementRules.SKU_OF_OTHER_LINE));
        assertThatThrownBy(() -> SupplementRules.plan("QT-1-BS1", lines, List.of(), Set.of(a.id(), b.id())))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_SUPPLEMENT_EMPTIES_ORDER));
        assertThat(SupplementRules.plan("QT-1-BS1", lines, List.of(new SupplementRules.Asked("LY-C", null)),
                Set.of(a.id(), b.id())).removed()).containsExactly(a, b);
    }

    @Test
    @DisplayName("a line written back as it is changes nothing; a supplement sent changes something")
    void changesAndEmptiness() {
        OrderLine a = line("LY-A", 20);
        assertThat(SupplementRules.changes(a, 20, new BigDecimal("2000"))).isFalse();
        assertThat(SupplementRules.changes(a, 21, new BigDecimal("2000"))).isTrue();
        assertThat(SupplementRules.changes(a, 20, new BigDecimal("1900"))).isTrue();
        // Audit round 2 Q1: a surcharge alone is a change too - the shipping one, or the carton one (amount or reason).
        assertThat(SupplementRules.changes(a, 20, new BigDecimal("2000"), new BigDecimal("10000.00"), null)).isFalse();
        assertThat(SupplementRules.changes(a, 20, new BigDecimal("2000"), new BigDecimal("12000"), null)).isTrue();
        assertThat(SupplementRules.changes(a, 20, new BigDecimal("2000"), new BigDecimal("10000"),
                new CartonSurcharge(new BigDecimal("500"), "Dong goi hai lop"))).isTrue();
        OrderLine surcharged = line("LY-S", 20).withCartonSurcharge(new CartonSurcharge(new BigDecimal("500"), "Lop"));
        assertThat(SupplementRules.changes(surcharged, 20, new BigDecimal("2000"), new BigDecimal("10000"),
                new CartonSurcharge(new BigDecimal("500"), "Lop"))).isFalse();
        assertThat(SupplementRules.changes(surcharged, 20, new BigDecimal("2000"), new BigDecimal("10000"),
                null)).as("removed").isTrue();
        assertThat(SupplementRules.changes(surcharged, 20, new BigDecimal("2000"), new BigDecimal("10000"),
                new CartonSurcharge(new BigDecimal("500"), "Khac"))).as("another reason").isTrue();
        assertThatThrownBy(() -> SupplementRules.requireChanges("QT-1-BS1", List.of(), List.of()))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.QUOTE_SUPPLEMENT_EMPTY));
        SupplementRules.requireChanges("QT-1-BS1", List.of(), List.of(new QuoteLineRemoval(UUID.randomUUID(),
                a.id(), a.sku(), 20, new BigDecimal("2000"))));
    }
}
