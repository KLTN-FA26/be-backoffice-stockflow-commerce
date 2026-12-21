package com.stockflow.customer.internal.domain;

import java.util.List;
import java.util.UUID;

/** Persistence port for one customer's contacts. Writers hold the customer's row lock first. */
public interface CustomerContactRepository {

    CustomerContacts of(UUID customerId);

    /**
     * Writes these contacts, demotions before promotions, and flushes: the partial unique index on the primary is
     * checked per statement, so the old primary must lose the mark in the database before the new one takes it.
     */
    void saveAll(List<CustomerContact> changed);

    void delete(CustomerContact contact);
}
