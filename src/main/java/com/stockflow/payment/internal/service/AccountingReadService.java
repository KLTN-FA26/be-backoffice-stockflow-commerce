package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.AccountingReadModel;
import com.stockflow.payment.internal.repository.AccountingEvidenceQuery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Read-only entry point; the existing installment service owns the business date. */
@Service
@Transactional(readOnly = true)
class AccountingReadService implements AccountingReadModel {
    private final AccountingEvidenceQuery query;
    private final InstallmentService installments;

    AccountingReadService(AccountingEvidenceQuery query, InstallmentService installments) {
        this.query = query;
        this.installments = installments;
    }

    @Override public LocalDate today() { return installments.today(); }
    @Override public List<Receipt> receipts(LocalDate from, LocalDate to, UUID customerId, String status) {
        return query.receipts(from, to, customerId, status);
    }
    @Override public List<Forecast> forecast(LocalDate today) { return query.forecast(today); }
    @Override public List<DebtEvent> debtEvents(UUID customerId) { return query.debtEvents(customerId); }
}
