package com.stockflow.customer.internal.repository;

import com.stockflow.customer.api.CustomerSummary;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public interface CustomerSearchRepository {
    Page<CustomerSummary> search(String search, String status, java.util.UUID segmentId, Pageable pageable);

    /**
     * {@link #search} with the sales-owner plan's filters: the stored owner (or the one who left), the owner state, and
     * only customers without a tax code (D41). Null filters match everything.
     */
    Page<CustomerSummary> search(String search, String status, java.util.UUID segmentId,
                                 java.util.UUID salesOwnerId, com.stockflow.customer.api.SalesOwnerState salesOwnerState,
                                 boolean taxCodeMissing, Pageable pageable);

    /**
     * {@link #search} restricted to {@code customerIds} as well (role screens K-1); null matches everything, an empty
     * set nothing.
     */
    Page<CustomerSummary> search(String search, String status, java.util.UUID segmentId,
                                 java.util.UUID salesOwnerId, com.stockflow.customer.api.SalesOwnerState salesOwnerState,
                                 boolean taxCodeMissing, java.util.Set<java.util.UUID> customerIds, Pageable pageable);

    /** Full names by customer id, in one query; unknown ids are absent. */
    java.util.Map<java.util.UUID, String> fullNames(java.util.Collection<java.util.UUID> customerIds);

    /** The province name of each customer's default shipping address, in one query; customers with none are absent. */
    java.util.Map<java.util.UUID, String> defaultShippingProvinceNames(java.util.Collection<java.util.UUID> customerIds);

    /** "line, ward, province" by address id, in one query; unknown ids are absent. */
    java.util.Map<java.util.UUID, String> addressLabels(java.util.Collection<java.util.UUID> addressIds);

    /** Name and code by customer id, in one query; unknown ids are absent. */
    java.util.Map<java.util.UUID, com.stockflow.customer.api.CustomerLabel> labels(
            java.util.Collection<java.util.UUID> customerIds);
}
