package com.stockflow.invoicing.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.SalesOwnership;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.invoicing.internal.domain.EInvoiceQueries;
import com.stockflow.identity.api.IdentityService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The rule of {@link EInvoiceReadScope} without a database (role screens C-I): who reads every customer's invoices, who
 * reads which, and that a set naming nobody is never "no restriction".
 */
class EInvoiceReadScopeTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-29T03:00:00Z"), ZoneOffset.UTC);

    private final EInvoiceQueries queries = mock(EInvoiceQueries.class);
    private final SalesOwnership ownership = mock(SalesOwnership.class);
    private final SalesReach reach = mock(SalesReach.class);
    private final EInvoiceReadScope scope = new EInvoiceReadScope(queries, ownership, reach,
            mock(IdentityService.class), CLOCK);

    private static CurrentUser user(String... permissions) {
        return new CurrentUser(UUID.randomUUID(), "u", Set.of(Role.SALES_STAFF),
                java.util.Arrays.stream(permissions).map(PermissionCode::parse)
                        .collect(java.util.stream.Collectors.toSet()), DataScope.ALL, Set.of(), Set.of());
    }

    @Test
    @DisplayName("a reader of every customer's invoices is never asked about the invoice's customer")
    void everyCustomerReaderIsNotChecked() {
        scope.requireReadable(user("einvoices:READ", "einvoices-all-customers:READ"), UUID.randomUUID());
        verifyNoInteractions(queries, ownership);
    }

    @Test
    @DisplayName("Sales read an invoice of a customer they act for; another's and a missing one are the same 404")
    void salesReadOnlyTheCustomersTheyActFor() {
        CurrentUser sale = user("einvoices:READ");
        UUID mine = UUID.randomUUID();
        UUID theirs = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        when(queries.customerOf(any())).thenAnswer(call -> call.getArgument(0).equals(mine) ? Optional.of(customer)
                : call.getArgument(0).equals(theirs) ? Optional.of(other) : Optional.empty());
        when(ownership.mayActFor(sale.userId(), customer, java.time.LocalDate.of(2026, 11, 29))).thenReturn(true);

        scope.requireReadable(sale, mine);
        assertThatThrownBy(() -> scope.requireReadable(sale, theirs)).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.EINVOICE_NOT_FOUND);
        assertThatThrownBy(() -> scope.requireReadable(sale, UUID.randomUUID()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.EINVOICE_NOT_FOUND);
    }

    @Test
    @DisplayName("the list: every customer for an every-customer reader, the reach's customers for Sales, nobody for "
            + "no user; responsibleToMe is owned and covered for everyone, and empty for a manager")
    void whoseInvoicesAListShows() {
        CurrentUser accountant = user("einvoices:READ", "einvoices-all-customers:READ");
        assertThat(scope.listable(accountant, false).all()).isTrue();
        verifyNoInteractions(reach);

        CurrentUser sale = user("einvoices:READ");
        UUID owned = UUID.randomUUID();
        UUID covered = UUID.randomUUID();
        UUID unowned = UUID.randomUUID();
        when(reach.reachOf(any(), any())).thenReturn(new SalesReach.Reach(sale.userId(), null, false, Set.of(owned),
                Set.of(covered), Set.of(unowned)));
        assertThat(scope.listable(sale, false).restriction()).containsExactlyInAnyOrder(owned, covered, unowned);
        assertThat(scope.listable(sale, true).restriction()).containsExactlyInAnyOrder(owned, covered);

        when(reach.reachOf(any(), any())).thenReturn(new SalesReach.Reach(accountant.userId(), null, true, Set.of(),
                Set.of(), Set.of()));
        assertThat(scope.listable(accountant, true).none()).as("a manager answers for none in particular").isTrue();
        assertThat(scope.listable(sale, false).all()).as("customer-sales-owners:UPDATE acts for everyone").isTrue();

        assertThat(scope.listable(null, false).none()).isTrue();
        assertThat(scope.listable(null, false).restriction()).isEmpty();
    }
}
