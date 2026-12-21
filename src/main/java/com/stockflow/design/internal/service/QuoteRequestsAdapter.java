package com.stockflow.design.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.api.QuoteRequests;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link QuoteRequests} over the project request service, which reads and closes requests for the design's own pages
 * too.
 */
@Component
class QuoteRequestsAdapter implements QuoteRequests {

    private final DesignProjectQuoteRequestService projectRequests;
    private final QuoteRequestMergeService merges;

    QuoteRequestsAdapter(DesignProjectQuoteRequestService projectRequests, QuoteRequestMergeService merges) {
        this.projectRequests = projectRequests;
        this.merges = merges;
    }

    @Override
    public Optional<ProjectRequest> projectRequest(UUID requestId) {
        if (requestId == null) {
            return Optional.empty();
        }
        return projectRequests.find(requestId).map(QuoteRequestsAdapter::toProjectRequest);
    }

    @Override
    public Optional<ProjectRequest> lockProjectRequest(UUID requestId) {
        if (requestId == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(toProjectRequest(projectRequests.lockedView(requestId)));
        } catch (BusinessException e) {
            if (e.errorCode() == ErrorCode.NOT_FOUND) {
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    public List<UUID> openProjectRequestsOf(UUID designId) {
        return designId == null ? List.of() : projectRequests.openRequestsOf(designId);
    }

    @Override
    public List<ProjectRequest> ofProject(UUID projectId) {
        return projectId == null ? List.of() : projectRequests.ofProject(projectId).stream()
                .map(QuoteRequestsAdapter::toProjectRequest).toList();
    }

    private static ProjectRequest toProjectRequest(DesignProjectQuoteRequestService.ProjectQuoteRequestView v) {
        DesignProjectQuoteRequestService.MergeView m = v.merge();
        return new ProjectRequest(v.id(), v.projectId(), v.projectName(), v.customerId(), v.desiredDeliveryDate(),
                v.requestedAt(), v.status().name(), v.lines().stream()
                .map(l -> new ProjectLine(l.designId(), l.designName(), l.designStatus().name(), l.customerSku(),
                        l.cartons(), l.returnReason(), l.statusSince())).toList(), v.closeReason(), v.deliveryAddressId(),
                m == null ? "NONE" : m.state(), v.deliveryAddressLabel(),
                m == null ? null : new Merge(m.quoteId(), m.quoteNumber(), m.quoteSent(), m.state(),
                        m.mergedIntoQuoteId(), m.mergedIntoQuoteNumber(), m.mergedIntoSent(), m.declineReason(),
                        m.decidedAt()), v.desiredDeliveryDates(), v.desiredBatchCount());
    }

    @Override
    public Optional<MergeAsk> lockMergeAsk(UUID requestId) {
        if (requestId == null) {
            return Optional.empty();
        }
        return merges.lockForDecision(requestId).filter(read -> read.view().merge() != null)
                .map(QuoteRequestsAdapter::toMergeAsk);
    }

    @Override
    public List<MergeAsk> pendingMergeAsks(java.util.Collection<UUID> quoteIds) {
        if (quoteIds == null || quoteIds.isEmpty()) {
            return List.of();
        }
        return merges.pendingOn(List.copyOf(quoteIds)).stream().map(QuoteRequestsAdapter::toMergeAsk).toList();
    }

    @Override
    public void closeMerged(UUID requestId, UUID intoQuoteId, UUID salesUserId) {
        merges.closeMerged(requestId, intoQuoteId, salesUserId);
    }

    @Override
    public void declineMerge(UUID requestId, String reason, UUID salesUserId) {
        merges.decline(requestId, reason, salesUserId);
    }

    private static MergeAsk toMergeAsk(QuoteRequestMergeService.MergeAskRead read) {
        DesignProjectQuoteRequestService.ProjectQuoteRequestView v = read.view();
        return new MergeAsk(v.id(), v.projectId(), read.customerId(), v.merge().quoteId(), read.state().name(),
                v.merge().mergedIntoQuoteId(), v.deliveryAddressId(), read.addressKey(), v.deliveryAddressLabel(),
                v.desiredDeliveryDate(), v.requestedAt(), v.lines().stream().map(l -> new MergeAskLine(l.designId(),
                l.designName(), l.customerSku(), l.cartons(), v.merge().onExisting().get(l.designId()))).toList(),
                v.desiredDeliveryDates());
    }

    @Override
    public void closeProject(UUID requestId, UUID salesUserId) {
        projectRequests.close(requestId, salesUserId);
    }

    @Override
    public boolean reopenProject(UUID requestId) {
        return requestId != null && projectRequests.reopenAfterPricingCancelled(requestId);
    }
}
