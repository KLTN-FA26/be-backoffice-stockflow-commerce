package com.stockflow.payment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.payment.internal.domain.BankEvidence;
import com.stockflow.payment.internal.repository.BankEvidenceQuery;
import com.stockflow.payment.internal.repository.BankTransferReadQuery;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BankEvidenceServiceTest {
    @Test
    void portalEnrichmentCannotExposeAnotherCustomersInstallmentEvenIfAnEvidenceLinkIsInconsistent() {
        var customer = UUID.randomUUID();
        var transaction = UUID.randomUUID();
        var own = new BankEvidence.Match(UUID.randomUUID(), 1, "Own installment", "HD-OWN",
                UUID.randomUUID(), "SO-OWN", customer);
        var other = new BankEvidence.Match(UUID.randomUUID(), 2, "Other customer", "HD-OTHER",
                UUID.randomUUID(), "SO-OTHER", UUID.randomUUID());
        var evidence = mock(BankEvidenceQuery.class);
        var transfers = mock(BankTransferReadQuery.class);
        var row = new BankEvidence.CustomerTransfer(transaction, Instant.now(), BigDecimal.TEN, "My message",
                "BANK-REF", "RECORDED", null, null, null, null, "RECEIPT", List.of());
        when(transfers.mine(customer, null, null, 0, 20)).thenReturn(PageResponse.of(List.of(row), 0, 20, 1));
        when(evidence.matches(List.of(transaction))).thenReturn(Map.of(transaction, List.of(own, other)));
        var result = new BankEvidenceService(evidence, transfers).mine(customer, null, null, 0, 20)
                .items().getFirst();
        assertThat(result.matchedInstallments()).containsExactly(own);
        assertThat(result.contractNumber()).isEqualTo("HD-OWN");
        assertThat(result.installmentName()).isEqualTo("Own installment");
        assertThat(result.content()).isEqualTo("My message");
    }
}
