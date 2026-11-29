package com.stockflow.customer.internal.domain;

import java.util.Optional;
import java.util.UUID;

/** Where customers' default payment schedules are kept (port). */
public interface PaymentScheduleRepository {

    Optional<PaymentSchedule> findByCustomerId(UUID customerId);

    PaymentSchedule save(PaymentSchedule schedule);

    /**
     * One page of the schedules awaiting accounting's approval ({@link PaymentSchedule#awaitingApproval()}), or of the
     * others when {@code awaitingApproval} is false, oldest {@code setAt} first - the order accounting works through
     * them. Restricted to {@code customerIds} unless null; never called with an empty set (the caller answers that).
     */
    com.stockflow.common.api.PageResponse<PaymentSchedule> queue(boolean awaitingApproval,
                                                                 java.util.Set<UUID> customerIds, int page, int size);
}
