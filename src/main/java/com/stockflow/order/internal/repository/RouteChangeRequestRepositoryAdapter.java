package com.stockflow.order.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.RouteChangeRequest;
import com.stockflow.order.internal.domain.RouteChangeRequestRepository;
import com.stockflow.order.internal.domain.RouteChangeStatus;
import com.stockflow.order.internal.entity.RouteChangeRequestJpaEntity;
import com.stockflow.order.internal.entity.RouteChangeRequestLineJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Repository;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * {@link RouteChangeRequestRepository} over {@code ordering.route_change_request} and its lines. A new change is
 * persisted REQUESTED and uncosted with its lines and flushed before what happened to it since is applied
 * ({@code tg_route_change_request_transition}, {@code tg_route_change_request_line_append}); afterwards its lines change
 * in place, their costs only.
 */
@Repository
class RouteChangeRequestRepositoryAdapter implements RouteChangeRequestRepository {

    private final RouteChangeRequestJpaRepository changes;
    private final EntityManager entityManager;

    RouteChangeRequestRepositoryAdapter(RouteChangeRequestJpaRepository changes, EntityManager entityManager) {
        this.changes = changes;
        this.entityManager = entityManager;
    }

    @Override
    public Optional<RouteChangeRequest> findById(UUID id) {
        return changes.findWithLines(id).map(RouteChangeRequestRepositoryAdapter::toDomain);
    }

    @Override
    public Optional<RouteChangeRequest> findForUpdate(UUID id) {
        RouteChangeRequestJpaEntity row = entityManager.find(RouteChangeRequestJpaEntity.class, id);
        if (row == null) {
            return Optional.empty();
        }
        entityManager.refresh(row, LockModeType.PESSIMISTIC_WRITE);
        return Optional.of(toDomain(row));
    }

    @Override
    public boolean openExists(UUID pricingRequestId) {
        return changes.openExists(pricingRequestId);
    }

    @Override
    public RouteChangeRequest save(RouteChangeRequest change) {
        RouteChangeRequestJpaEntity row = entityManager.find(RouteChangeRequestJpaEntity.class, change.id());
        if (row == null) {
            row = new RouteChangeRequestJpaEntity(change.id(), change.pricingRequestId(), change.fromRouteId(),
                    change.warehouseId(), change.reason(), change.requestedBy(), change.requestedAt());
            for (RouteChangeRequest.Line line : change.lines()) {
                row.addLine(new RouteChangeRequestLineJpaEntity(line.pricingRequestLineId(), line.producerId()));
            }
            entityManager.persist(row);
            entityManager.flush();
        } else if (row.getVersion() != change.version()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Route change %s changed since it was read".formatted(change.id()));
        }
        Map<UUID, RouteChangeRequestLineJpaEntity> lines = row.getLines().stream()
                .collect(Collectors.toMap(RouteChangeRequestLineJpaEntity::getPricingRequestLineId, Function.identity()));
        for (RouteChangeRequest.Line line : change.lines()) {
            lines.get(line.pricingRequestLineId()).cost(line.currentUnitCost(), line.proposedUnitCost());
        }
        row.apply(change.status().name(), change.costedBy(), change.costedAt(), change.costValidUntil(),
                change.costNote(), change.costRose(), change.decidedBy(), change.decidedAt(), change.decisionNote(),
                change.appliedRouteId(), change.withdrawnBy(), change.withdrawnAt(), change.withdrawReason());
        entityManager.flush();
        return toDomain(row);
    }

    private static RouteChangeRequest toDomain(RouteChangeRequestJpaEntity row) {
        return new RouteChangeRequest(row.getId(), row.getPricingRequestId(),
                RouteChangeStatus.valueOf(row.getStatus()), row.getFromRouteId(), row.getWarehouseId(),
                row.getReason(), row.getRequestedBy(), row.getRequestedAt(), row.getCostedBy(), row.getCostedAt(),
                row.getCostValidUntil(), row.getCostNote(), row.getCostRose(), row.getDecidedBy(), row.getDecidedAt(),
                row.getDecisionNote(), row.getAppliedRouteId(), row.getWithdrawnBy(), row.getWithdrawnAt(),
                row.getWithdrawReason(), row.getLines().stream()
                        .map(l -> new RouteChangeRequest.Line(l.getPricingRequestLineId(), l.getProducerId(),
                                l.getCurrentUnitCost(), l.getProposedUnitCost())).toList(), row.getVersion());
    }
}
