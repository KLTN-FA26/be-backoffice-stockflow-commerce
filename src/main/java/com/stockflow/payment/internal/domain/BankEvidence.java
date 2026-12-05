package com.stockflow.payment.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Read-only evidence values; portal values deliberately contain no review metadata. */
public final class BankEvidence {
    private BankEvidence() { }
    public record Match(UUID installmentId, int installmentSeq, String installmentName, String contractNumber,
                        UUID orderId, String orderNumber, UUID customerId) { }
    public record Origin(UUID bankTransactionId, String providerTransactionId, String bankReference) { }
    public record Summary(long count, BigDecimal totalAmount, String currency) { }
    public record CustomerTransfer(UUID id, Instant transactionAt, BigDecimal amount, String content,
                                   String bankReference, String status, Integer installmentSeq,
                                   String installmentName, String contractNumber, String orderNumber,
                                   String receiptNumber, java.util.List<Match> matchedInstallments) {
        public CustomerTransfer withMatches(java.util.List<Match> matches) {
            var one = matches.size() == 1 ? matches.getFirst() : null;
            return new CustomerTransfer(id, transactionAt, amount, content, bankReference, status,
                    one == null ? installmentSeq : one.installmentSeq(),
                    one == null ? installmentName : one.installmentName(),
                    one == null ? contractNumber : one.contractNumber(),
                    one == null ? orderNumber : one.orderNumber(), receiptNumber, matches);
        }
    }
}
