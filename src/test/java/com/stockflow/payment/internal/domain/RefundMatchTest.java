package com.stockflow.payment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/**
 * Bank ledger rule L1: money going out is the refund the Accountant recorded when the bank reference is the statement
 * reference (15 BR-03 spelling) and the amounts are equal - nothing else. And what the outgoing transfer's own life is:
 * matched on arrival or later, released when the refund is voided, never assigned to installments.
 */
class RefundMatchTest {

    private static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    private static final UUID ACCOUNTANT = Identifiers.newId();

    private static BankTransaction out(String reference, String amount) {
        return BankTransaction.received(BankTransaction.Provider.SEPAY, BankTransaction.Source.WEBHOOK,
                new BankTransfer("9001", "0071001234567", new BigDecimal(amount), "CONG TY CK hoan tien khach", reference,
                        null, NOW.minusSeconds(60), "{}", BankTransfer.Direction.OUT, null), NOW);
    }

    private static BankTransaction in(String reference, String amount) {
        return BankTransaction.received(BankTransaction.Provider.SEPAY, BankTransaction.Source.WEBHOOK,
                new BankTransfer("9002", "0071001234567", new BigDecimal(amount), "x", reference, null,
                        NOW.minusSeconds(60), "{}"), NOW);
    }

    private static RefundRecord refund(String reference, String amount) {
        return RefundRecord.record(Identifiers.newId(), Identifiers.newId(), "SO-20261201-000007",
                new BigDecimal(amount), "VND", LocalDate.of(2026, 12, 5), reference, null, ACCOUNTANT, NOW,
                LocalDate.of(2026, 12, 5));
    }

    @Test
    @DisplayName("same reference and amount match; case and whitespace are not a difference (BR-03)")
    void sameReferenceAndAmount() {
        assertThat(RefundMatch.matches(out("FT26339ABC", "1500000"), refund("FT26339ABC", "1500000"))).isTrue();
        assertThat(RefundMatch.matches(out("FT26339ABC", "1500000"), refund("ft 26339 abc", "1500000.00"))).isTrue();
        assertThat(RefundMatch.matches(out(" ft26339abc ", "1500000"), refund("FT26339ABC", "1500000"))).isTrue();
    }

    @Test
    @DisplayName("another reference, another amount, no reference on the transfer: no match - the content is never read")
    void nothingElseMatches() {
        assertThat(RefundMatch.matches(out("FT26339ABC", "1500000"), refund("FT26339ABD", "1500000"))).isFalse();
        assertThat(RefundMatch.matches(out("FT26339ABC", "1500000"), refund("FT26339ABC", "1499999"))).isFalse();
        assertThat(RefundMatch.matches(out(null, "1500000"), refund("SEPAY-9001", "1500000")))
                .as("a transfer without a bank reference matches no refund").isFalse();
    }

    @Test
    @DisplayName("a voided refund is not a match; a transfer already decided does not wait for one; money in never matches")
    void onlyLiveRefundsAndOpenTransfers() {
        RefundRecord voided = refund("FT26339ABC", "1500000");
        voided.voidRecord("wrong order", ACCOUNTANT, NOW);
        assertThat(RefundMatch.matches(out("FT26339ABC", "1500000"), voided)).isFalse();

        BankTransaction ignored = out("FT26339ABC", "1500000");
        ignored.needsReview(BankTransaction.ReviewReason.NO_REFUND_MATCHED, "x", null, null, NOW);
        ignored.ignore("bank fee", ACCOUNTANT, NOW);
        assertThat(RefundMatch.matches(ignored, refund("FT26339ABC", "1500000"))).isFalse();

        assertThat(RefundMatch.matches(in("FT26339ABC", "1500000"), refund("FT26339ABC", "1500000"))).isFalse();
    }

    @Test
    @DisplayName("matched on arrival (RECEIVED) or later (NEEDS_REVIEW): APPLIED with the refund record, no reviewer")
    void matchedOnArrivalOrLater() {
        BankTransaction now = out("FT1", "1500000");
        UUID refund = Identifiers.newId();
        now.refundMatched(refund, NOW);
        assertThat(now.status()).isEqualTo(BankTransactionStatus.APPLIED);
        assertThat(now.refundRecordId()).isEqualTo(refund);
        assertThat(now.receiptId()).isNull();
        assertThat(now.reviewedBy()).isNull();
        assertThat(BankMatch.of(now.transfer().direction(), now.status())).isEqualTo(BankMatch.REFUND_MATCHED);
        assertThatThrownBy(() -> now.refundMatched(Identifiers.newId(), NOW))
                .satisfies(e -> assertThat(((BusinessException) e).errorCode())
                        .isEqualTo(ErrorCode.BANK_TRANSACTION_NOT_OPEN));

        BankTransaction later = out("FT2", "1500000");
        later.needsReview(BankTransaction.ReviewReason.NO_REFUND_MATCHED, "none yet", null, null, NOW);
        assertThat(later.waitsForRefund()).isTrue();
        later.refundMatched(refund, NOW.plusSeconds(60));
        assertThat(later.status()).isEqualTo(BankTransactionStatus.APPLIED);
        assertThat(later.reviewReason()).isNull();
    }

    @Test
    @DisplayName("the refund voided: the transfer waits for a refund again, no link left")
    void voidedRefundReleasesTheTransfer() {
        BankTransaction t = out("FT1", "1500000");
        t.refundMatched(Identifiers.newId(), NOW);
        t.refundVoided("FT1", NOW.plusSeconds(10));
        assertThat(t.status()).isEqualTo(BankTransactionStatus.NEEDS_REVIEW);
        assertThat(t.reviewReason()).isEqualTo(BankTransaction.ReviewReason.NO_REFUND_MATCHED);
        assertThat(t.refundRecordId()).isNull();
        assertThat(BankMatch.of(t.transfer().direction(), t.status())).isEqualTo(BankMatch.UNMATCHED);
        assertThat(t.waitsForRefund()).isTrue();

        BankTransaction notMatched = out("FT2", "1500000");
        notMatched.refundVoided("FT2", NOW);
        assertThat(notMatched.status()).as("nothing to release").isEqualTo(BankTransactionStatus.RECEIVED);
    }

    @Test
    @DisplayName("money going out is never assigned to installments, never gets an installment reason, may be ignored")
    void outgoingIsNotIncoming() {
        BankTransaction t = out("FT1", "1500000");
        assertThatThrownBy(t::requireIncoming)
                .satisfies(e -> assertThat(((BusinessException) e).errorCode())
                        .isEqualTo(ErrorCode.BANK_TRANSACTION_OUTGOING));
        assertThatThrownBy(() -> t.applied(Identifiers.newId(), null, NOW))
                .satisfies(e -> assertThat(((BusinessException) e).errorCode())
                        .isEqualTo(ErrorCode.BANK_TRANSACTION_OUTGOING));
        assertThatIllegalArgumentException().isThrownBy(() -> t.needsReview(BankTransaction.ReviewReason.OVERPAYMENT,
                "x", null, null, NOW));
        assertThatIllegalArgumentException().isThrownBy(() -> in("FT3", "1000").needsReview(
                BankTransaction.ReviewReason.NO_REFUND_MATCHED, "x", null, null, NOW));

        t.needsReview(BankTransaction.ReviewReason.NO_REFUND_MATCHED, "none", null, null, NOW);
        t.ignore("bank fee, not a refund", ACCOUNTANT, NOW);
        assertThat(t.status()).isEqualTo(BankTransactionStatus.IGNORED);
        assertThat(BankMatch.of(t.transfer().direction(), t.status())).isEqualTo(BankMatch.IGNORED);
    }

    @Test
    @DisplayName("one value per row: in APPLIED is matched, out APPLIED is refund matched, waiting is unmatched either way")
    void matchStatuses() {
        for (BankTransfer.Direction direction : BankTransfer.Direction.values()) {
            assertThat(BankMatch.of(direction, BankTransactionStatus.RECEIVED)).isEqualTo(BankMatch.UNMATCHED);
            assertThat(BankMatch.of(direction, BankTransactionStatus.NEEDS_REVIEW)).isEqualTo(BankMatch.UNMATCHED);
            assertThat(BankMatch.of(direction, BankTransactionStatus.IGNORED)).isEqualTo(BankMatch.IGNORED);
        }
        assertThat(BankMatch.of(BankTransfer.Direction.IN, BankTransactionStatus.APPLIED))
                .isEqualTo(BankMatch.MATCHED);
        assertThat(BankMatch.of(BankTransfer.Direction.OUT, BankTransactionStatus.APPLIED))
                .isEqualTo(BankMatch.REFUND_MATCHED);
    }
}
