package com.stockflow.payment;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.payment.api.Receivables;
import com.stockflow.payment.internal.domain.BankEvidence;
import com.stockflow.payment.internal.domain.BankTransaction;
import com.stockflow.payment.internal.domain.PaymentReceipt;
import com.stockflow.payment.internal.service.BankTransactionService;
import com.stockflow.payment.internal.service.PaymentReceiptService;
import com.stockflow.payment.internal.domain.BankTransactionLog;
import com.stockflow.payment.internal.domain.BankTransfer;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentReminders;
import com.stockflow.payment.internal.service.BankEvidenceService;
import com.stockflow.payment.internal.service.HandoverGrantService;
import com.stockflow.payment.internal.service.InstallmentService;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real signed contracts and reference rows exercise PostgreSQL predicates and grant/debt isolation. */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class AccountingEvidenceIntegrationTest {
    @Autowired ApplicationContext context;
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired PaymentService payments;
    @Autowired InstallmentService installments;
    @Autowired InstallmentBook book;
    @Autowired InstallmentReminders reminders;
    @Autowired HandoverGrantService grants;
    @Autowired BankTransactionService bankTransactions;
    @Autowired PaymentReceiptService receiptService;
    @Autowired com.stockflow.payment.api.HandoverBlocks handoverBlocks;
    @Autowired BankTransactionLog bank;
    @Autowired BankEvidenceService evidence;
    @Autowired Receivables receivables;

    ConfirmedOrders orders;
    UUID customer;
    CurrentUser sales;
    ConfirmedOrders.Line line;
    LocalDate today;

    @BeforeEach
    void fixtures() {
        orders = new ConfirmedOrders(context);
        customer = tx.execute(s -> ReferenceRows.customer(em));
        UUID user = tx.execute(s -> ReferenceRows.user(em));
        sales = new CurrentUser(user, "sales", Set.of(Role.SALES_STAFF),
                Set.of(PermissionCode.of("sales-contracts", Action.UPDATE)), DataScope.ALL, Set.of());
        var sku = CustomerSkuRows.issue(jdbc, tx, em, customer, 50);
        line = ConfirmedOrders.Line.cartons(sku, 2, 1000);
        today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
    }

    @Test
    void grantOpensOnlyTheBatchGateAndRevokeRestoresItWhileDebtAndRemindersRemain() {
        var signed = orders.signed(customer, List.of(new SalesContracts.Installment("Before delivery",
                "BEFORE_DELIVERY", null, new BigDecimal("100"), null, 1)), line);
        UUID batch = batch(signed.orderId());
        tx.executeWithoutResult(s -> installments.released(signed.orderId(), Instant.now().minusSeconds(3 * 86400L), batch));
        var before = book.find(signed.seq(1)).orElseThrow();
        assertThat(payments.dueBeforeHandover(signed.orderId(), batch)).isEqualByComparingTo(before.outstanding());
        assertThat(handoverBlocks.ofOrder(signed.orderId(), List.of(batch)).get(batch).grantable()).isTrue();
        var grant = grants.grant(signed.orderId(), batch, "Customer will transfer tomorrow", sales);
        assertThat(payments.dueBeforeHandover(signed.orderId(), batch)).isZero();
        var block = handoverBlocks.ofOrder(signed.orderId(), List.of(batch)).get(batch);
        assertThat(block.handoverGrantId()).isEqualTo(grant.id());
        assertThat(block.amountDue()).isZero();
        assertThat(block.installments()).extracting(b -> b.installmentId()).contains(before.id());
        assertThat(grants.liveGrantsOfBatches(List.of(batch))).containsEntry(batch, grant.id());
        var listed = grants.list(signed.orderId(), 0, 20);
        assertThat(listed.totalElements()).isEqualTo(1);
        var view = listed.items().getFirst();
        assertThat(view.orderNumber()).isEqualTo(signed.orderNumber());
        assertThat(view.batchSeq()).isEqualTo(1);
        assertThat(view.grantedBy()).isEqualTo(sales.userId());
        assertThat(view.grantedByName()).isEqualTo("test-" + sales.userId());
        assertThat(view.live()).isTrue();
        assertThat(payments.dueBeforeHandover(signed.orderId(), null)).isEqualByComparingTo(before.outstanding());
        var after = book.find(before.id()).orElseThrow();
        assertThat(after.paidAmount()).isZero();
        assertThat(after.dueDate()).isEqualTo(before.dueDate());
        assertThat(after.status()).isEqualTo(before.status());
        assertThat(reminders.candidates(today)).extracting(InstallmentReminders.Candidate::installmentId)
                .contains(before.id());
        assertThatThrownBy(() -> grants.grant(signed.orderId(), batch, "Again", sales))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.HANDOVER_GRANT_CONFLICT));
        var revoked = grants.revoke(signed.orderId(), batch, sales);
        assertThat(revoked.id()).isEqualTo(grant.id());
        assertThat(handoverBlocks.ofOrder(signed.orderId(), List.of(batch)).get(batch).handoverGrantId()).isNull();
        assertThat(grants.view(revoked).live()).isFalse();
        assertThat(revoked.revokedBy()).isEqualTo(sales.userId());
        assertThat(payments.dueBeforeHandover(signed.orderId(), batch)).isEqualByComparingTo(before.outstanding());
        assertThat(grants.grant(signed.orderId(), batch, "New commitment", sales).id()).isNotEqualTo(grant.id());
    }

    @Test
    void signingDebtIncludesTodayAndIsNeverLiftedByAGrant() {
        var signed = orders.signed(customer, line);
        var row = receivables.receivables(today, customer).getFirst();
        assertThat(row.receivable()).isZero();
        assertThat(row.signingOverdue()).isZero();
        assertThat(row.signingUnpaid()).isEqualByComparingTo(signed.total());
        assertThat(row.totalOwed()).isEqualByComparingTo(signed.total());
        UUID batch = batch(signed.orderId());
        assertThat(handoverBlocks.ofOrder(signed.orderId(), List.of(batch)).get(batch).grantable()).isFalse();
        assertThatThrownBy(() -> grants.grant(signed.orderId(), batch, "Existing commitment", sales))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.HANDOVER_GRANT_CONFLICT));
        assertThat(payments.dueBeforeHandover(signed.orderId(), batch)).isEqualByComparingTo(signed.total());
        var tomorrow = receivables.receivables(today.plusDays(1), customer).getFirst();
        assertThat(tomorrow.signingOverdue()).isEqualByComparingTo(signed.total());
        assertThat(book.overdue(customer, today.plusDays(1)).amount()).isEqualByComparingTo(signed.total());
        assertThat(tomorrow.overdueForCreditCheck()).isEqualByComparingTo(signed.total());
        assertThat(reminders.candidates(today.plusDays(1))).extracting(InstallmentReminders.Candidate::installmentId)
                .contains(signed.seq(1));
    }

    /**
     * A grant given while only the batch's own money was owed lifts that money only: a signing receipt voided later
     * holds the batch back again, the grant still live, and the batch is no longer grantable.
     */
    @Test
    void aVoidedSigningReceiptHoldsTheGrantedBatchBackAgain() {
        var signed = orders.signed(customer, List.of(
                new SalesContracts.Installment("Deposit", "ON_SIGNING", null, new BigDecimal("30"), 0, null),
                new SalesContracts.Installment("Before delivery", "BEFORE_DELIVERY", null, new BigDecimal("70"), null,
                        1)), line);
        var confirmed = orders.pay(signed);
        UUID batch = batch(signed.orderId());
        UUID signing = signed.seq(1);
        BigDecimal deposit = book.find(signing).orElseThrow().amount();
        tx.executeWithoutResult(s -> installments.released(signed.orderId(), Instant.now().minusSeconds(86400L), batch));
        assertThat(payments.dueBeforeHandover(signed.orderId(), batch)).isPositive();
        var grant = grants.grant(signed.orderId(), batch, "Customer will transfer on delivery", sales);
        assertThat(payments.dueBeforeHandover(signed.orderId(), batch)).isZero();

        UUID accountantId = tx.execute(s -> ReferenceRows.user(em));
        receiptService.voidReceipt(new PaymentReceiptService.VoidReceiptCommand(confirmed.receiptId(),
                "Bounced transfer", true, accountantId));
        assertThat(payments.dueBeforeHandover(signed.orderId(), batch)).isEqualByComparingTo(deposit);
        var block = handoverBlocks.ofOrder(signed.orderId(), List.of(batch)).get(batch);
        assertThat(block.handoverGrantId()).isEqualTo(grant.id());
        assertThat(block.amountDue()).isEqualByComparingTo(deposit);
        assertThat(block.grantable()).isFalse();
        assertThat(grants.liveGrantsOfBatches(List.of(batch))).containsEntry(batch, grant.id());
    }

    @Test
    void filtersTotalsAndCustomerIsolationUseTheWholeSetAndBankTime() {
        var signed = orders.signed(customer, line);
        UUID other = tx.execute(s -> ReferenceRows.customer(em));
        var start = today.plusYears(50).atStartOfDay(ZoneId.of("Asia/Ho_Chi_Minh")).toInstant();
        var mine = transfer(start, "10", signed.seq(1), customer);
        transfer(start.plusSeconds(60), "20", signed.seq(1), customer);
        transfer(start.minusSeconds(1), "30", signed.seq(1), customer);
        transfer(start, "40", null, null);
        transfer(start, "50", null, other);
        var summary = evidence.summary(List.of("NEEDS_REVIEW"), BankTransfer.Direction.IN, start, start.plusSeconds(86400), null);
        assertThat(summary.count()).isEqualTo(4);
        assertThat(summary.totalAmount()).isEqualByComparingTo("120");
        var exact = evidence.summary(List.of("NEEDS_REVIEW"), BankTransfer.Direction.IN, start, start.plusSeconds(86400), new BigDecimal("10"));
        assertThat(exact.count()).isEqualTo(1);
        assertThat(bank.search(Set.of(), BankTransfer.Direction.IN, start, start.plusSeconds(86400), new BigDecimal("10"), 0, 20).rows())
                .extracting(BankTransaction::id).containsExactly(mine);
        assertThat(evidence.matches(List.of(mine)).get(mine).getFirst().orderId()).isEqualTo(signed.orderId());
        // Transfers waiting for review - each hinting at this customer and installment - are shown to nobody.
        assertThat(evidence.mine(customer, null, null, 0, 20).totalElements()).isZero();
        assertThat(evidence.mine(other, null, null, 0, 20).items()).isEmpty();
    }

    @Test
    void customerSeesOnlyTransfersRecordedAsTheirOwnReceiptNeverAHintNorAVoidedOne() {
        UUID payerB = tx.execute(s -> ReferenceRows.customer(em));
        var signedA = orders.signed(customer, line);
        var signedB = orders.signed(payerB,
                ConfirmedOrders.Line.cartons(CustomerSkuRows.issue(jdbc, tx, em, payerB, 50), 2, 1000));
        UUID accountantId = tx.execute(s -> ReferenceRows.user(em));
        var accountant = new CurrentUser(accountantId, "accountant", Set.of(Role.ACCOUNTANT),
                Set.of(PermissionCode.of("bank-transactions", Action.UPDATE)), DataScope.ALL, Set.of());
        var at = Instant.now().minusSeconds(600);
        // B typed B's own code, but the money is A's: a hint at B, then the Accountant assigns it to A.
        UUID hinted = transfer(at, "10", signedB.seq(1), payerB);
        UUID onlyHint = transfer(at.plusSeconds(1), "11", signedA.seq(1), customer);
        assertThat(evidence.mine(payerB, null, null, 0, 20).totalElements()).isZero();
        assertThat(evidence.mine(customer, null, null, 0, 20).totalElements()).isZero();

        var assigned = bankTransactions.assign(hinted, new BankTransactionService.AssignCommand(customer,
                List.of(new PaymentReceipt.Payment(signedA.seq(1), new BigDecimal("10"))), null), accountant);
        var shown = evidence.mine(customer, signedA.orderId(), signedA.seq(1), 0, 20);
        assertThat(shown.items()).extracting(BankEvidence.CustomerTransfer::id).containsExactly(hinted);
        assertThat(shown.items().getFirst().status()).isEqualTo("RECORDED");
        assertThat(shown.items().getFirst().contractNumber()).isEqualTo(signedA.contractNumber());
        assertThat(shown.items().getFirst().receiptNumber()).isEqualTo(assigned.receiptReference());
        assertThat(evidence.mine(payerB, null, null, 0, 20).totalElements()).isZero();

        receiptService.voidReceipt(new PaymentReceiptService.VoidReceiptCommand(
                assigned.transaction().receiptId(), "Assigned to the wrong customer", false, accountantId));
        bankTransactions.receiptVoided(assigned.transaction().receiptId(), assigned.receiptReference());
        assertThat(evidence.mine(customer, null, null, 0, 20).totalElements()).isZero();
        assertThat(evidence.mine(payerB, null, null, 0, 20).totalElements()).isZero();
        assertThat(onlyHint).isNotNull();
    }

    UUID batch(UUID order) {
        return jdbc.queryForObject("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? ORDER BY b.seq LIMIT 1
                """, UUID.class, order);
    }

    UUID transfer(Instant at, String amount, UUID installment, UUID owner) {
        var t = BankTransaction.received(BankTransaction.Provider.SEPAY, BankTransaction.Source.WEBHOOK,
                new BankTransfer(Identifiers.newId().toString(), "123456", new BigDecimal(amount), "My content",
                        Identifiers.newId().toString(), null, at, "{\"test\":true}"), Instant.now());
        tx.executeWithoutResult(s -> {
            bank.keep(t);
            var locked = bank.lock(t.id()).orElseThrow();
            locked.needsReview(BankTransaction.ReviewReason.OVERPAYMENT, "Internal note", installment, owner,
                    Instant.now());
            bank.save(locked);
        });
        return t.id();
    }
}
