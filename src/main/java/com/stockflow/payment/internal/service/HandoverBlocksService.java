package com.stockflow.payment.internal.service;

import com.stockflow.payment.api.HandoverBlocks;
import com.stockflow.payment.internal.repository.HandoverGrantRepository;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link HandoverBlocks}: for each delivery batch of a schedule, what {@code dueBeforeHandover} would answer and the
 * installments behind it (HOP-DONG-API-2 §C6 BS1) - read from one read of the order's installments, by the same rule
 * ({@link InstallmentService#holdsHandoverBack}), so the schedule never says a batch may leave when the handover would
 * refuse it, nor the other way round.
 */
@Service
@Transactional(readOnly = true)
public class HandoverBlocksService implements HandoverBlocks {

    private final InstallmentBook book;
    private final HandoverGrantRepository handoverGrants;

    HandoverBlocksService(InstallmentBook book, HandoverGrantRepository handoverGrants) {
        this.handoverGrants = handoverGrants;
        this.book = book;
    }

    @Override
    public Map<UUID, HandoverBlock> ofOrder(UUID orderId, Collection<UUID> deliveryBatchIds) {
        List<Installment> ofOrder = book.ofOrder(orderId);
        if (ofOrder.isEmpty() || deliveryBatchIds == null) {
            return Map.of();
        }
        Map<UUID, UUID> granted = handoverGrants.liveGrantIds(orderId);
        String currency = ofOrder.getFirst().currency();
        Map<UUID, HandoverBlock> blocks = new LinkedHashMap<>();
        for (UUID batchId : deliveryBatchIds) {
            List<Installment> holding = ofOrder.stream()
                    .filter(i -> InstallmentService.holdsHandoverBack(i, batchId))
                    .sorted(Comparator.comparingInt(Installment::seq)).toList();
            BigDecimal due = holding.stream().map(Installment::outstanding).reduce(BigDecimal.ZERO, BigDecimal::add);
            UUID grant = granted.get(batchId);
            blocks.put(batchId, new HandoverBlock(batchId, grant != null ? BigDecimal.ZERO : due, currency,
                    holding.stream().filter(i -> i.outstanding().signum() > 0)
                            .map(i -> new BlockingInstallment(i.id(), i.seq(), i.milestone().name(),
                                    i.deliveryBatchId(), i.outstanding(), i.dueDate(), i.status().name()))
                            .toList(), grant));
        }
        return blocks;
    }
}
