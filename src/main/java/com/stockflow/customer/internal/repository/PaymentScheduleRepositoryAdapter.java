package com.stockflow.customer.internal.repository;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.customer.api.PaymentMilestone;
import com.stockflow.customer.internal.domain.PaymentSchedule;
import com.stockflow.customer.internal.domain.PaymentScheduleRepository;
import com.stockflow.customer.internal.entity.PaymentScheduleJpaEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
class PaymentScheduleRepositoryAdapter implements PaymentScheduleRepository {

    private final PaymentScheduleJpaRepository jpa;

    PaymentScheduleRepositoryAdapter(PaymentScheduleJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    public Optional<PaymentSchedule> findByCustomerId(UUID customerId) {
        return jpa.findByCustomerId(customerId).map(PaymentScheduleRepositoryAdapter::toDomain);
    }

    @Override
    public PaymentSchedule save(PaymentSchedule schedule) {
        PaymentScheduleJpaEntity entity = jpa.findById(schedule.id())
                .orElseGet(() -> new PaymentScheduleJpaEntity(schedule.id(), schedule.customerId()));
        List<PaymentScheduleJpaEntity.InstallmentRow> rows = new ArrayList<>();
        for (int i = 0; i < schedule.installments().size(); i++) {
            PaymentSchedule.Installment line = schedule.installments().get(i);
            rows.add(new PaymentScheduleJpaEntity.InstallmentRow(i + 1, line.name(), line.percent(), line.milestone(),
                    line.dueDays()));
        }
        entity.apply(rows, schedule.setBy(), schedule.setAt(), schedule.approvedBy(), schedule.approvedAt(),
                schedule.note());
        return toDomain(jpa.saveAndFlush(entity));
    }

    @Override
    public PageResponse<PaymentSchedule> queue(Boolean awaitingApproval, Set<UUID> customerIds, int page, int size) {
        if (customerIds != null && customerIds.isEmpty()) {
            // An empty IN list is not portable JPQL, and a scope naming nobody must never read as "no filter".
            return PageResponse.empty(page, size);
        }
        Pageable pageable = Pages.of(page, size);
        Page<UUID> ids = idsOf(awaitingApproval, customerIds, pageable);
        if (ids.isEmpty()) {
            return PageResponse.of(List.of(), page, size, ids.getTotalElements());
        }
        Map<UUID, PaymentSchedule> loaded = new HashMap<>();
        jpa.findAllWithInstallments(ids.getContent()).forEach(e -> loaded.put(e.getId(), toDomain(e)));
        return PageResponse.of(ids.getContent().stream().map(loaded::get).filter(java.util.Objects::nonNull).toList(),
                page, size, ids.getTotalElements());
    }

    /** The ids of one page, newest change first: those awaiting approval, the others, or (null) both. */
    private Page<UUID> idsOf(Boolean awaitingApproval, Set<UUID> customerIds, Pageable pageable) {
        if (awaitingApproval == null) {
            return customerIds == null ? jpa.findAllIds(pageable) : jpa.findAllIdsOf(customerIds, pageable);
        }
        boolean awaiting = awaitingApproval;
        return customerIds == null
                ? awaiting ? jpa.findAwaitingIds(PaymentMilestone.AFTER_DELIVERY, pageable)
                        : jpa.findSettledIds(PaymentMilestone.AFTER_DELIVERY, pageable)
                : awaiting ? jpa.findAwaitingIdsOf(PaymentMilestone.AFTER_DELIVERY, customerIds, pageable)
                        : jpa.findSettledIdsOf(PaymentMilestone.AFTER_DELIVERY, customerIds, pageable);
    }

    private static PaymentSchedule toDomain(PaymentScheduleJpaEntity e) {
        return new PaymentSchedule(e.getId(), e.getCustomerId(), e.getInstallments().stream()
                .map(r -> new PaymentSchedule.Installment(r.getName(), r.getPercent(), r.getMilestone(),
                        r.getDueDays())).toList(),
                e.getSetBy(), e.getSetAt(), e.getApprovedBy(), e.getApprovedAt(), e.getNote(), e.getVersion());
    }
}
