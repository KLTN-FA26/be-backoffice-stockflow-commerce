package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Flow audit 2026-12-03 §6.4: an accepted supplementary quote amends its order - the order back from its contract, its
 * lines and fee lines replaced - and its contract is reopened at the next revision, the schedule and plan redone or
 * marked stale so it is not sent as it was.
 */
class OrderAmendmentTest {

    private static final Instant NOW = Instant.parse("2026-12-03T03:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 3);
    private static final UUID SALES = UUID.randomUUID();
    private static final ContractParty SELLER = new ContractParty("Seller", "0101", "1 A St", "Ms A", "Director");
    private static final ContractParty BUYER = new ContractParty("Buyer", null, "2 B St", "Mr B", "Owner");

    private static OrderLine line(UUID id, String sku, int cartons, long price) {
        return Order.line(id, new Sku(sku), cartons * 50, Money.vnd(price), null).withTax(BigDecimal.TEN)
                .withCartons(UUID.randomUUID(), cartons, 50).withShippingPlan(List.of(cartons), BigDecimal.ZERO);
    }

    private static Order order(OrderLine... lines) {
        return Order.draft(OrderNumber.of(TODAY, 9), UUID.randomUUID(), UUID.randomUUID(), List.of(lines), NOW);
    }

    private static SalesContract contract(Order order) {
        List<ContractTerms.LineEntry> entries = order.lines().stream()
                .map(l -> new ContractTerms.LineEntry(l.id(), l.cartons())).toList();
        List<DeliveryBatch> schedule = ContractTerms.schedule(order, List.of(new ContractTerms.BatchEntry(
                TODAY.plusDays(20), TODAY.plusDays(20), entries)));
        List<PlannedInstallment> plan = ContractTerms.plan(order, 1, List.of(new ContractTerms.InstallmentEntry(
                "On signing", PaymentMilestone.ON_SIGNING, null, new BigDecimal("100"), null, null)), false, null);
        return SalesContract.draft(UUID.randomUUID(), "HD-9", order, SELLER, BUYER, 0, schedule, plan);
    }

    @Test
    @DisplayName("the order waiting for its contract goes back to DRAFT and takes the amended lines and fees")
    void amendsADraftOrder() {
        UUID a = UUID.randomUUID();
        Order order = order(line(a, "LY-A", 20, 2_000));
        order.amend(List.of(line(a, "LY-A", 20, 2_000)), List.of(OrderFee.of(UUID.randomUUID(), FeeKind.PLATE_FEE,
                new Sku("LY-A"), Money.vnd(500_000), BigDecimal.TEN)));
        UUID plateFee = order.fees().getFirst().id();
        order.sendContract(SALES, NOW);
        order.pullTransitions();

        assertThatThrownBy(() -> order.amend(List.of(line(a, "LY-A", 30, 2_000)), List.of()))
                .as("not while its contract waits").isInstanceOf(InvalidOrderTransitionException.class);
        order.reopenContractForAmendment(SALES, NOW);
        assertThat(order.status()).isEqualTo(OrderStatus.DRAFT);
        assertThat(order.pullTransitions()).singleElement().satisfies(t -> {
            assertThat(t.from()).isEqualTo(OrderStatus.PENDING_CONTRACT);
            assertThat(t.reason()).isEqualTo("CONTRACT_AMENDED");
        });

        Money before = order.total();
        UUID added = UUID.randomUUID();
        order.amend(List.of(line(a, "LY-A", 30, 2_000), line(added, "LY-B", 10, 3_000)), List.of(
                OrderFee.of(UUID.randomUUID(), FeeKind.PLATE_FEE, new Sku("ly-a"), Money.vnd(500_000), BigDecimal.TEN),
                OrderFee.of(UUID.randomUUID(), FeeKind.PLATE_FEE, new Sku("LY-B"), Money.vnd(400_000), BigDecimal.TEN)));
        assertThat(order.lines()).extracting(OrderLine::id).containsExactly(a, added);
        assertThat(order.findLine(a).orElseThrow().cartons()).isEqualTo(30);
        assertThat(order.fees()).hasSize(2);
        assertThat(order.fees().getFirst().id()).as("a fee of the same kind and SKU keeps its id").isEqualTo(plateFee);
        assertThat(order.feesReplaced()).isTrue();
        assertThat(order.total().amount()).isGreaterThan(before.amount());
    }

    @Test
    @DisplayName("lines are each id and SKU once, holding nothing; an order is never amended to no line")
    void refusesMalformedAmendments() {
        UUID a = UUID.randomUUID();
        Order order = order(line(a, "LY-A", 20, 2_000));
        assertThatThrownBy(() -> order.amend(List.of(), List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> order.amend(List.of(line(a, "LY-A", 20, 2_000), line(a, "LY-B", 1, 2_000)),
                List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> order.amend(List.of(line(a, "LY-A", 20, 2_000),
                line(UUID.randomUUID(), "ly-a", 1, 2_000)), List.of())).isInstanceOf(IllegalArgumentException.class);
        OrderLine held = line(UUID.randomUUID(), "LY-C", 1, 2_000);
        held.attachReservations(List.of(UUID.randomUUID()));
        assertThatThrownBy(() -> order.amend(List.of(held), List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a sent contract reopens at the next revision; an amended DRAFT is stale until it fits the order")
    void contractReopenedAndStale() {
        UUID a = UUID.randomUUID();
        Order order = order(line(a, "LY-A", 20, 2_000));
        SalesContract contract = contract(order);
        assertThatThrownBy(contract::reopenForAmendment).as("a draft is not reopened")
                .isInstanceOf(com.stockflow.common.error.BusinessException.class);
        contract.send(order, NOW, SALES, "documents/hd-9.pdf");
        order.sendContract(SALES, NOW);

        SentRevision ended = contract.reopenForAmendment();
        assertThat(ended.revision()).isEqualTo(1);
        assertThat(contract.status()).isEqualTo(SalesContractStatus.DRAFT);
        assertThat(contract.revision()).isEqualTo(2);
        assertThat(contract.sentAt()).isNull();

        order.reopenContractForAmendment(SALES, NOW);
        order.amend(List.of(line(a, "LY-A", 30, 2_000)), List.of());
        assertThat(contract.contentMismatches(order)).containsExactly("UNSCHEDULED_LINES", "PLAN_TOTAL_MISMATCH");
        contract.amend(contract.schedule(), contract.plan(), NOW);
        assertThat(contract.contentStaleSince()).isEqualTo(NOW);
        assertThatThrownBy(() -> contract.requireSendable(order, NOW))
                .satisfies(e -> assertThat(((com.stockflow.common.error.BusinessException) e).errorCode())
                        .isEqualTo(com.stockflow.common.error.ErrorCode.CONTRACT_CONTENT_STALE));

        SalesContract redone = contract(order);
        contract.amend(redone.schedule(), redone.plan(), null);
        assertThat(contract.contentMismatches(order)).isEmpty();
        assertThat(contract.contentStaleSince()).isNull();
    }
}
