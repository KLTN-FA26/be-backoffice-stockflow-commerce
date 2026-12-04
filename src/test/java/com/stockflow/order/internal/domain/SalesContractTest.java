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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 4B-4 (kltn-docs 14 §4.3 steps 11-16, §5.2, BR-14): a sales contract's life. */
class SalesContractTest {

    private static final Instant NOW = Instant.parse("2026-11-09T03:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 9);
    private static final UUID SALES = UUID.randomUUID();
    private static final ContractParty SELLER = new ContractParty("Seller", "0101", "1 A St", "Ms A", "Director");
    private static final ContractParty BUYER = new ContractParty("Buyer", null, "2 B St", "Mr B", "Owner");

    private static Order order(boolean cartons) {
        OrderLine line = Order.line(UUID.randomUUID(), new Sku("LY-A"), 1000, Money.vnd(2_000), null)
                .withTax(BigDecimal.TEN);
        if (cartons) {
            line = line.withCartons(UUID.randomUUID(), 20, 50);
        }
        return Order.draft(OrderNumber.of(TODAY, 3), UUID.randomUUID(), UUID.randomUUID(), List.of(line), NOW);
    }

    private static SalesContract contract(Order order, LocalDate window) {
        List<DeliveryBatch> schedule = ContractTerms.schedule(order, List.of(new ContractTerms.BatchEntry(window,
                window, List.of(new ContractTerms.LineEntry(order.lines().getFirst().id(), 20)))));
        List<PlannedInstallment> plan = ContractTerms.plan(order, 1, List.of(new ContractTerms.InstallmentEntry(
                "On signing", PaymentMilestone.ON_SIGNING, null, new BigDecimal("100"), null, null)), false, null);
        return SalesContract.draft(UUID.randomUUID(), "HD-1", order, SELLER, BUYER, 2, schedule, plan);
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    @Test
    @DisplayName("drawn up for a draft order of cartons only")
    void forADraftOrderOfCartons() {
        assertThatThrownBy(() -> SalesContract.requireContractable(order(false)))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.SALES_CONTRACT_ORDER_NOT_CARTONS);
        Order placed = order(true);
        placed.sendContract(SALES, NOW);
        assertThatThrownBy(() -> SalesContract.requireContractable(placed))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.SALES_CONTRACT_ORDER_NOT_DRAFT);
        SalesContract contract = contract(order(true), TODAY.plusDays(20));
        assertThat(contract.status()).isEqualTo(SalesContractStatus.DRAFT);
        assertThat(contract.freeSampleRounds()).isEqualTo(2);
    }

    @Test
    @DisplayName("draft → sent → signed; locked once sent; a signed contract is never cancelled (BR-14)")
    void sentAndSigned() {
        Order order = order(true);
        SalesContract contract = contract(order, TODAY.plusDays(20));
        contract.revise(order, 3, contract.schedule(), contract.plan());
        assertThat(contract.freeSampleRounds()).isEqualTo(3);

        contract.send(order, NOW, SALES, "documents/hd-1.pdf");
        assertThat(contract.status()).isEqualTo(SalesContractStatus.SENT);
        assertThat(contract.sentDocumentKey()).isEqualTo("documents/hd-1.pdf");
        assertThatThrownBy(() -> contract.revise(order, 1, contract.schedule(), contract.plan()))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);
        assertThatThrownBy(() -> contract.send(order, NOW, SALES, "x"))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);

        assertThatThrownBy(() -> contract.sign(TODAY.plusDays(1), "k", "signed.pdf", NOW, SALES))
                .as("signed tomorrow").extracting(SalesContractTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> contract.sign(TODAY.minusDays(1), "k", "signed.pdf", NOW, SALES))
                .as("signed before it was sent").extracting(SalesContractTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        contract.sign(TODAY, "documents/signed.pdf", "signed.pdf", NOW, SALES);
        assertThat(contract.status()).isEqualTo(SalesContractStatus.SIGNED);
        assertThat(contract.signedOn()).isEqualTo(TODAY);
        assertThatThrownBy(() -> contract.cancel("changed our mind", NOW, SALES))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);
    }

    @Test
    @DisplayName("plan 2 section A: what sendBlockers says is what send refuses, the first blocker first")
    void readinessIsWhatSendRefuses() {
        Order order = order(true);
        SalesContract missing = contract(order, null);
        List<SendBlocker> blockers = missing.sendBlockers(order, NOW);
        assertThat(blockers).extracting(SendBlocker::code).containsExactly("WINDOW_MISSING");
        assertThat(blockers.getFirst().field()).isEqualTo("deliverySchedule[0].windowStart");
        assertThat(blockers.getFirst().params()).containsEntry("batch", 1);
        assertThat(blockers.getFirst().messageKey()).isNotBlank();
        assertThatThrownBy(() -> missing.send(order, NOW, SALES, "x"))
                .hasMessage(blockers.getFirst().refusal().getMessage())
                .extracting(SalesContractTest::code).isEqualTo(blockers.getFirst().refusal().errorCode());

        SalesContract past = contract(order, TODAY.minusDays(1));
        assertThat(past.sendBlockers(order, NOW)).extracting(SendBlocker::code).containsExactly("WINDOW_PAST");
        assertThatThrownBy(() -> past.send(order, NOW, SALES, "x"))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.DELIVERY_SCHEDULE_INVALID);

        SalesContract ready = contract(order, TODAY.plusDays(20));
        assertThat(ready.sendBlockers(order, NOW)).as("ready: send succeeds").isEmpty();
        ready.send(order, NOW, SALES, "x");
        assertThat(ready.status()).isEqualTo(SalesContractStatus.SENT);
        assertThat(ready.sendBlockers(order, NOW)).extracting(SendBlocker::code).containsExactly("NOT_DRAFT");
        assertThatThrownBy(() -> ready.send(order, NOW, SALES, "x"))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);
    }

    @Test
    @DisplayName("sent with every window known and none in the past")
    void notSentWithoutItsWindows() {
        Order order = order(true);
        assertThatThrownBy(() -> contract(order, null).send(order, NOW, SALES, "x"))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.DELIVERY_SCHEDULE_INVALID);
        assertThatThrownBy(() -> contract(order, TODAY.minusDays(1)).send(order, NOW, SALES, "x"))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.DELIVERY_SCHEDULE_INVALID);
    }

    @Test
    @DisplayName("C-06 (14 §5.2): only the documented edges, every pair of statuses")
    void onlyTheDocumentedEdgesExist() {
        java.util.Map<SalesContractStatus, java.util.Set<SalesContractStatus>> allowed = java.util.Map.of(
                SalesContractStatus.DRAFT, java.util.Set.of(SalesContractStatus.SENT, SalesContractStatus.CANCELLED),
                // DRAFT again is the customer's change request; SIGNED a paper signed by both recorded from SENT.
                SalesContractStatus.SENT, java.util.Set.of(SalesContractStatus.CUSTOMER_SIGNED,
                        SalesContractStatus.SIGNED, SalesContractStatus.CANCELLED, SalesContractStatus.DRAFT),
                SalesContractStatus.CUSTOMER_SIGNED, java.util.Set.of(SalesContractStatus.SIGNED,
                        SalesContractStatus.CANCELLED),
                SalesContractStatus.SIGNED, java.util.Set.of(SalesContractStatus.COMPLETED,
                        SalesContractStatus.LIQUIDATED),
                SalesContractStatus.COMPLETED, java.util.Set.of(),
                SalesContractStatus.LIQUIDATED, java.util.Set.of(),
                SalesContractStatus.CANCELLED, java.util.Set.of());
        for (SalesContractStatus from : SalesContractStatus.values()) {
            for (SalesContractStatus to : SalesContractStatus.values()) {
                assertThat(from.canTransitionTo(to)).as("%s -> %s", from, to)
                        .isEqualTo(allowed.get(from).contains(to));
            }
        }
    }

    @Test
    @DisplayName("C-06: a draft is not signed, a completed one not reopened; a signed one completes once (C-03)")
    void invalidTransitionsAreRefused() {
        Order order = order(true);
        SalesContract draft = contract(order, TODAY.plusDays(20));
        assertThatThrownBy(draft::requireSignable).extracting(SalesContractTest::code)
                .isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);
        assertThatThrownBy(() -> draft.sign(TODAY, "k", "signed.pdf", NOW, SALES)).extracting(SalesContractTest::code)
                .isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);
        assertThatThrownBy(() -> draft.complete(NOW)).extracting(SalesContractTest::code)
                .isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);

        draft.send(order, NOW, SALES, "x");
        draft.sign(TODAY, "k", "signed.pdf", NOW, SALES);
        assertThat(draft.complete(NOW)).isTrue();
        assertThat(draft.status()).isEqualTo(SalesContractStatus.COMPLETED);
        assertThatThrownBy(() -> draft.cancel("too late", NOW, SALES)).extracting(SalesContractTest::code)
                .isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);
        assertThatThrownBy(() -> draft.revise(order, 1, draft.schedule(), draft.plan()))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);
    }

    @Test
    @DisplayName("A5: a sent contract answers that it is sent before anything is checked of what was sent with the edit")
    void aSentContractIsNotRevisable() {
        Order order = order(true);
        SalesContract contract = contract(order, TODAY.plusDays(20));
        contract.requireRevisable(order);
        contract.send(order, NOW, SALES, "x");
        assertThatThrownBy(() -> contract.requireRevisable(order)).extracting(SalesContractTest::code)
                .isEqualTo(ErrorCode.SALES_CONTRACT_STATUS_INVALID);
    }

    @Test
    @DisplayName("cancelled before it is signed, with a reason; a new one may then be drawn up")
    void cancelled() {
        Order order = order(true);
        SalesContract draft = contract(order, TODAY.plusDays(20));
        assertThatThrownBy(() -> draft.cancel(" ", NOW, SALES))
                .extracting(SalesContractTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        draft.cancel("The customer wants two batches", NOW, SALES);
        assertThat(draft.status()).isEqualTo(SalesContractStatus.CANCELLED);
        assertThat(draft.status().live()).isFalse();

        SalesContract sent = contract(order, TODAY.plusDays(20));
        sent.send(order, NOW, SALES, "x");
        sent.cancel("Refused by the customer", NOW, SALES);
        assertThat(sent.cancellationReason()).isEqualTo("Refused by the customer");
    }
}
