package com.stockflow.order.internal.controller;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The customer page's filter on the contract list, alone and with "responsible to me". */
class SalesContractListCustomerFilterTest {

    private final UUID mine = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();

    @Test
    void oneCustomerAloneOrWithinTheCallersReach() {
        assertThat(SalesContractListController.customers(null, null)).isNull();
        assertThat(SalesContractListController.customers(Set.of(mine), null)).containsExactly(mine);
        assertThat(SalesContractListController.customers(null, other)).containsExactly(other);
        assertThat(SalesContractListController.customers(Set.of(mine), mine)).containsExactly(mine);
        // A customer the caller does not answer for: an empty list, never every contract.
        assertThat(SalesContractListController.customers(Set.of(mine), other)).isEmpty();
    }
}
