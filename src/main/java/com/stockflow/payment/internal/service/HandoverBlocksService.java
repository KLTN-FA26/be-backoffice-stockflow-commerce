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
            List<Installment> owing = holding.stream().filter(i -> i.outstanding().signum() > 0).toList();
            UUID grant = granted.get(batchId);
            // The same sum dueBeforeHandover answers: under a live grant, without the batch's own before-delivery money.
            BigDecimal due = owing.stream()
                    .filter(i -> grant == null || !InstallmentService.liftedByGrant(i, batchId))
                    .map(Installment::outstanding).reduce(BigDecimal.ZERO, BigDecimal::add);
            // A grant would open the batch only if everything holding it back is the batch's own money before delivery.
            boolean grantable = !owing.isEmpty()
                    && owing.stream().allMatch(i -> InstallmentService.liftedByGrant(i, batchId));
            blocks.put(batchId, new HandoverBlock(batchId, due, currency,
                    owing.stream().map(i -> new BlockingInstallment(i.id(), i.seq(), i.milestone().name(),
                                    i.deliveryBatchId(), i.outstanding(), i.dueDate(), i.status().name()))
                            .toList(), grant, grantable));
        }
        return blocks;
    }
}
