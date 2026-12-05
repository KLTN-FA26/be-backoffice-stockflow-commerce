package com.stockflow.payment.internal.controller;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.payment.internal.domain.BankTransfer;
import com.stockflow.payment.internal.service.BankEvidenceService;
import com.stockflow.payment.internal.service.BankTransactionService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class BankEvidenceControllerTest {
    private final BankTransactionService transactions = mock(BankTransactionService.class);
    private final BankEvidenceService evidence = mock(BankEvidenceService.class);
    private final BankTransactionController controller = new BankTransactionController(transactions,
            mock(CustomerService.class), mock(IdentityService.class), evidence,
            new com.fasterxml.jackson.databind.ObjectMapper());

    @Test
    void summaryUsesInclusiveVietnamBusinessDaysAndKeepsInstantCompatibility() {
        var staff = user(Role.ACCOUNTANT);
        controller.summary("APPLIED", "IN", "2026-12-05", "2026-12-05", null, staff);
        verify(evidence).summary(List.of("APPLIED"), BankTransfer.Direction.IN, Instant.parse("2026-12-04T17:00:00Z"),
                Instant.parse("2026-12-05T17:00:00Z"), null);
        controller.summary(null, "ALL", "2026-12-04T17:00:00Z", "2026-12-05T17:00:00Z", null, staff);
        verify(evidence).summary(List.of(), null, Instant.parse("2026-12-04T17:00:00Z"),
                Instant.parse("2026-12-05T17:00:00Z"), null);
    }

    @Test
    void theTotalOfMoneyInNeverAddsMoneyGoingOut() {
        controller.summary(null, "IN", null, null, null, user(Role.ACCOUNTANT));
        verify(evidence).summary(List.of(), BankTransfer.Direction.IN, null, null, null);
        controller.summary(null, "OUT", null, null, null, user(Role.ACCOUNTANT));
        verify(evidence).summary(List.of(), BankTransfer.Direction.OUT, null, null, null);
        assertThatThrownBy(() -> controller.summary(null, "SIDEWAYS", null, null, null, user(Role.ACCOUNTANT)))
                .isInstanceOf(com.stockflow.common.error.BusinessException.class);
    }

    @Test
    void customersCannotReadOneTransferOrStaffSummaryEvenWithSharedPermissions() {
        assertThatThrownBy(() -> controller.one(UUID.randomUUID(), user(Role.CUSTOMER)))
                .isInstanceOf(com.stockflow.common.error.BusinessException.class);
        assertThatThrownBy(() -> controller.summary(null, "IN", null, null, null, user(Role.CUSTOMER)))
                .isInstanceOf(com.stockflow.common.error.BusinessException.class);
        verifyNoInteractions(transactions, evidence);
    }

    private static CurrentUser user(Role role) {
        return new CurrentUser(UUID.randomUUID(), "test", Set.of(role), Set.of(), DataScope.ALL, Set.of());
    }
}
