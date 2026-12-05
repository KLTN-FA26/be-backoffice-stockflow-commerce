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
 */
@Service
@Transactional
public class HandoverGrantService {
    private final HandoverGrantRepository grants;
    private final InstallmentOrders orders;
    private final Clock clock;
    private final IdentityService identities;

    public HandoverGrantService(HandoverGrantRepository grants, InstallmentOrders orders, Clock clock,
                                IdentityService identities) {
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

    private void writable(UUID orderId, UUID batchId, CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        user.require("sales-contracts", Action.UPDATE);
        var order = orders.lockForPayment(orderId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (!orders.hasPaymentBatch(orderId, batchId)) throw new BusinessException(ErrorCode.NOT_FOUND);
        if (java.util.Set.of("CANCELLED", "COMPLETED", "CLOSED").contains(order.status())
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
