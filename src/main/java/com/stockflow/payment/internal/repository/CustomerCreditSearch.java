package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.CustomerCredit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.UUID;

/**
 * The customer credits as lists read them (P8; kltn-docs 15 §4.5 step 16a): by customer, status and source order,
 * changed last first (SORT-COL-0303). Kept apart from {@code CustomerMoneyBook}, which is what the money needs.
 */
public interface CustomerCreditSearch {

    Page<CustomerCredit> credits(UUID customerId, CustomerCredit.Status status, UUID sourceOrderId, Pageable pageable);
}
