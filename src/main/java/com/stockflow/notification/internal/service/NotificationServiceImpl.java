package com.stockflow.notification.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.notification.api.ContractSignOtpMail;
import com.stockflow.notification.api.DeliveryAttemptSummary;
import com.stockflow.notification.api.NotificationService;
import com.stockflow.notification.api.PortalInvitationMail;
import com.stockflow.notification.internal.domain.DeliveryStatus;
import com.stockflow.notification.internal.entity.DeliveryLogJpaEntity;
import com.stockflow.notification.internal.repository.DeliveryLogJpaRepository;

import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** Exposes delivery evidence without permitting callers to bypass the durable event workflow. */
@Service
@Transactional
class NotificationServiceImpl implements NotificationService {

    private final DeliveryLogJpaRepository logs;
    private final NotificationSender sender;

    NotificationServiceImpl(DeliveryLogJpaRepository logs, NotificationSender sender) {
        this.logs = logs;
        this.sender = sender;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void sendPortalInvitation(PortalInvitationMail mail) {
        sender.sendPortalInvitation(mail);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void sendPasswordReset(com.stockflow.notification.api.PasswordResetMail mail) {
        sender.sendPasswordReset(mail);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void sendContractSignOtp(ContractSignOtpMail mail) {
        sender.sendContractSignOtp(mail);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<DeliveryAttemptSummary> productionOrderDeliveries(UUID productionOrderId, int page, int size) {
        return attempts(ProductionOrderMailListener.references(productionOrderId), page, size);
    }

    @Override
    @Transactional(readOnly = true)
    public List<DeliveryAttemptSummary> productionOrderLatestDeliveries(UUID productionOrderId) {
        // Every attempt, newest first: a handful per message kind, never paged - the first of each kind is its latest,
        // whichever send (the events' own, or a re-send by staff) it belongs to.
        java.util.Map<String, DeliveryAttemptSummary> latest = new java.util.LinkedHashMap<>();
        logs.findByOperationReferenceIn(ProductionOrderMailListener.references(productionOrderId), NEWEST_FIRST)
                .forEach(log -> {
                    DeliveryAttemptSummary attempt = summary(log);
                    latest.putIfAbsent(attempt.mailType() == null ? log.getOperationReference() : attempt.mailType(),
                            attempt);
                });
        return List.copyOf(latest.values());
    }

    private static final Sort NEWEST_FIRST = Sort.by(Sort.Direction.DESC, "createdAt", "id");

    private PageResponse<DeliveryAttemptSummary> attempts(List<String> references, int page, int size) {
        var pageable = Pages.of(page, size, NEWEST_FIRST);
        return Pages.toResponse(logs.findByOperationReferenceIn(references, pageable)
                .map(NotificationServiceImpl::summary));
    }

    private static DeliveryAttemptSummary summary(DeliveryLogJpaEntity log) {
        boolean failed = log.getStatus() == DeliveryStatus.FAILED;
        boolean gaveUp = failed && log.isTerminal()
                && !ProductionOrderMailListener.SUPERSEDED_BY_STOP.equals(log.getError());
        return new DeliveryAttemptSummary(
                log.getId(),
                log.getChannel().name(),
                log.getStatus().name(),
                log.getCreatedAt(),
                log.getSentAt(),
                log.getError(),
                log.getDeliveryGeneration(),
                log.getAttemptNumber(),
                log.getRecipient(),
                log.getTemplateCode(),
                mailType(log.getOperationReference()),
                failed && !log.isTerminal() ? log.getNextAttemptAt() : null,
                gaveUp);
    }

    /**
     * The kind of a producer's message, from its reference: {@code production-order:<id>:<kind>}, a re-send by staff
     * {@code production-order:<id>:<kind>:<generation>}.
     */
    static String mailType(String reference) {
        String[] parts = reference == null ? new String[0] : reference.split(":");
        if (parts.length < 3) {
            return null;
        }
        String segment = parts[2];
        for (ProductionOrderMessages.Kind kind : ProductionOrderMessages.Kind.values()) {
            if (kind.segment.equals(segment)) {
                return kind.name();
            }
        }
        return null;
    }
}
