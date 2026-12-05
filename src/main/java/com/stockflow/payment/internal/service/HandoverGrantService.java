package com.stockflow.payment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.payment.api.HandoverBlocks;
import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.internal.domain.HandoverGrant;
import com.stockflow.payment.internal.repository.HandoverGrantRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Sales may release one batch before payment. Lock order: order row first, then grant writes, as every payment/order
 * write does. Handover takes that same order lock, so a revocation and a handover cannot pass each other.
 * No installment, due date, balance, credit position or reminder is written here.
 *
 * <p>What a grant lifts is only the batch's own installments before delivery ({@code InstallmentService.liftedByGrant}),
 * and only where the handover knows the batch: a shipment carrying a batch ({@code OrderService.recordHandover}). A
 * legacy whole-order handover ({@code OrderService.markShipped}, a shipment recording no contents) knows no batch, so no
 * grant applies there and none is offered for such an order.</p>
 */
@Service
@Transactional
public class HandoverGrantService {
    private final HandoverGrantRepository grants;
    private final InstallmentOrders orders;
    private final Clock clock;
    private final IdentityService identities;
    private final HandoverBlocks blocks;

    public HandoverGrantService(HandoverGrantRepository grants, InstallmentOrders orders, Clock clock,
                                IdentityService identities, HandoverBlocks blocks) {
        this.blocks = blocks;
        this.grants = grants;
        this.orders = orders;
        this.clock = clock;
        this.identities = identities;
    }

    /**
     * A grant as the accountant's list reads it: the stored facts, plus who granted and revoked it by name and which
     * order and batch it opened, so the list needs no call per row. {@code live}: not revoked.
     */
    public record GrantView(UUID id, UUID orderId, String orderNumber, UUID batchId, Integer batchSeq,
                            LocalDate batchWindowStart, LocalDate batchWindowEnd, String reason, UUID grantedBy,
                            String grantedByName, Instant grantedAt, UUID revokedBy, String revokedByName,
                            Instant revokedAt, boolean live) {
    }

    @Auditable(action = AuditAction.GRANT, resourceType = "payment-handover-grant", resourceId = "#batchId",
            details = "{orderId: #orderId, reason: #reason}")
    public HandoverGrant grant(UUID orderId, UUID batchId, String reason, CurrentUser user) {
        writable(orderId, batchId, user);
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A reason of 1 to 500 characters is required");
        }
        if (grants.liveBatches(orderId).contains(batchId)) {
            throw new BusinessException(ErrorCode.HANDOVER_GRANT_CONFLICT, "Batch already has a live grant");
        }
        // Read under the order's lock, which every receipt and void takes first: a grant opens a batch held back only
        // by its own money before delivery, never one an installment on signing or one tied to no batch holds back.
        var block = blocks.ofOrder(orderId, List.of(batchId)).get(batchId);
        if (block == null || !block.grantable()) {
            throw new BusinessException(ErrorCode.HANDOVER_GRANT_CONFLICT,
                    "Only a batch held back by nothing but its own installments before delivery can be granted");
        }
        var grant = new HandoverGrant(Identifiers.newId(), orderId, batchId, reason.strip(), user.userId(),
                clock.instant(), null, null);
        grants.insert(grant);
        return grant;
    }

    @Auditable(action = AuditAction.REVOKE, resourceType = "payment-handover-grant", resourceId = "#batchId")
    public HandoverGrant revoke(UUID orderId, UUID batchId, CurrentUser user) {
        writable(orderId, batchId, user);
        var grant = grants.live(orderId, batchId).orElseThrow(() ->
                new BusinessException(ErrorCode.HANDOVER_GRANT_CONFLICT, "Batch has no live grant"));
        var revoked = grant.revoke(user.userId(), clock.instant());
        grants.revoke(revoked);
        return revoked;
    }

    /**
     * Order statuses with nothing left to hand over (order :: api {@code OrderStatus}, by name: payment does not depend
     * on order): delivered, returned, refunded, completed, cancelled or closed.
     */
    private static final java.util.Set<String> ENDED = java.util.Set.of("DELIVERED", "RETURN_REQUESTED", "RETURNED",
            "REFUNDED", "PARTIALLY_REFUNDED", "COMPLETED", "CANCELLED", "CLOSED");

    private void writable(UUID orderId, UUID batchId, CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        user.require("sales-contracts", Action.UPDATE);
        var order = orders.lockForPayment(orderId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (!orders.hasPaymentBatch(orderId, batchId)) throw new BusinessException(ErrorCode.NOT_FOUND);
        if (ENDED.contains(order.status())
                || orders.handedOverGoods(orderId).batchIds().contains(batchId)) {
            throw new BusinessException(ErrorCode.HANDOVER_GRANT_CONFLICT, "Batch has left or order is closed");
        }
    }

    /** Newest grant first, one page, with the total count of the same filter. */
    @Transactional(readOnly = true)
    public PageResponse<GrantView> list(UUID orderId, int page, int size) {
        var pageable = Pages.of(page, size);
        int p = pageable.getPageNumber();
        int n = pageable.getPageSize();
        return PageResponse.of(views(grants.list(orderId, p, n)), p, n, grants.count(orderId));
    }

    /**
     * The live grant of each of {@code batchIds} that has one (batch id to grant id), for a list of installments to
     * say which ones no longer hold their batch back. Read only.
     */
    @Transactional(readOnly = true)
    public Map<UUID, UUID> liveGrantsOfBatches(java.util.Collection<UUID> batchIds) {
        return grants.liveGrantIdsOfBatches(batchIds);
    }

    /** {@link #views} of one grant, for the answer to a grant or a revocation. */
    @Transactional(readOnly = true)
    public GrantView view(HandoverGrant grant) {
        return views(List.of(grant)).getFirst();
    }

    /** Names and batch labels resolved in two bulk reads, whatever the number of grants. */
    private List<GrantView> views(List<HandoverGrant> page) {
        Map<UUID, String> names = identities.displayNames(page.stream()
                .flatMap(g -> Stream.of(g.grantedBy(), g.revokedBy())).filter(Objects::nonNull).distinct().toList());
        Map<UUID, InstallmentOrders.DeliveryBatchLabel> labels = orders.deliveryBatchLabels(
                page.stream().map(HandoverGrant::batchId).distinct().toList());
        return page.stream().map(g -> {
            var label = labels.get(g.batchId());
            return new GrantView(g.id(), g.orderId(), label == null ? null : label.orderNumber(), g.batchId(),
                    label == null ? null : label.seq(), label == null ? null : label.windowStart(),
                    label == null ? null : label.windowEnd(), g.reason(), g.grantedBy(), names.get(g.grantedBy()),
                    g.grantedAt(), g.revokedBy(), g.revokedBy() == null ? null : names.get(g.revokedBy()),
                    g.revokedAt(), g.revokedAt() == null);
        }).toList();
    }
}
