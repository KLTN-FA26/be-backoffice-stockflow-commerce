package com.stockflow.payment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.payment.internal.domain.BankEvidence;
import com.stockflow.payment.internal.repository.BankEvidenceQuery;
import com.stockflow.payment.internal.repository.BankTransferReadQuery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-only evidence enrichment and strictly scoped customer transfers. */
@Service
@Transactional(readOnly = true)
public class BankEvidenceService {
    private final BankEvidenceQuery evidence;
    private final BankTransferReadQuery transfers;

    public BankEvidenceService(BankEvidenceQuery evidence, BankTransferReadQuery transfers) {
        this.evidence = evidence;
        this.transfers = transfers;
    }
    public Map<UUID, List<BankEvidence.Match>> matches(Collection<UUID> ids) { return evidence.matches(ids); }
    public Map<UUID, String> receiptNumbers(Collection<UUID> ids) { return evidence.receiptNumbers(ids); }
    /** @param direction IN, OUT, or null for both ways: the list's own filter */
    public BankEvidence.Summary summary(Collection<String> statuses,
                                        com.stockflow.payment.internal.domain.BankTransfer.Direction direction,
                                        Instant from, Instant to, BigDecimal amount) {
        return transfers.summary(statuses, direction, from, to, amount);
    }
    public PageResponse<BankEvidence.CustomerTransfer> mine(UUID customer, UUID order, UUID installment,
                                                           int page, int size) {
        var found = transfers.mine(customer, order, installment, Math.max(0, page),
                Math.min(Math.max(1, size), com.stockflow.common.persistence.Pages.MAX_PAGE_SIZE));
        var links = evidence.matches(found.items().stream().map(BankEvidence.CustomerTransfer::id).toList());
        return found.map(t -> t.withMatches(links.getOrDefault(t.id(), List.of()).stream()
                .filter(m -> customer.equals(m.customerId())).toList()));
    }
}
