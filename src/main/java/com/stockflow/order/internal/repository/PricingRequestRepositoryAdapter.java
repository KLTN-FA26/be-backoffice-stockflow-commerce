package com.stockflow.order.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.entity.PricingRequestJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link PricingRequestRepository} over {@code ordering.pricing_request} and its lines.
 *
 * <p>A new request is persisted in its first state with its lines and flushed before what happened to it since is
 * applied ({@code tg_pricing_request_transition} takes only an AWAITING_ROUTE insert).</p>
 */
@Repository
class PricingRequestRepositoryAdapter implements PricingRequestRepository {

    private final PricingRequestJpaRepository requests;
    private final EntityManager entityManager;

    PricingRequestRepositoryAdapter(PricingRequestJpaRepository requests, EntityManager entityManager) {
        this.requests = requests;
        this.entityManager = entityManager;
    }

    @Override
    public Optional<PricingRequest> findById(UUID id) {
        return requests.findWithLines(id).map(this::toDomain);
    }

    @Override
    public List<PricingRequest> findAllById(java.util.Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        java.util.Map<UUID, PricingRequestJpaEntity> rows = new java.util.HashMap<>();
        requests.findAllWithLines(ids).forEach(row -> rows.put(row.getId(), row));
        return ids.stream().distinct().map(rows::get).filter(java.util.Objects::nonNull)
                .map(PricingRequestPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public Optional<PricingRequest> findForUpdate(UUID id) {
        PricingRequestJpaEntity row = entityManager.find(PricingRequestJpaEntity.class, id);
        if (row == null) {
            return Optional.empty();
        }
        // A row already in the persistence context would not be re-read by a locking query: refresh re-reads it FOR UPDATE.
        entityManager.refresh(row, LockModeType.PESSIMISTIC_WRITE);
        return Optional.of(toDomain(row));
    }

    @Override
    public long nextNumberSequence() {
        return requests.nextNumberSequence();
    }

    @Override
    public PricingRequest save(PricingRequest request) {
        PricingRequestJpaEntity row = entityManager.find(PricingRequestJpaEntity.class, request.id());
        if (row == null) {
            row = PricingRequestPersistenceMapper.toNewRow(request);
            entityManager.persist(row);
            entityManager.flush();
        } else if (row.getVersion() != request.version()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Pricing request %s changed since it was read".formatted(request.requestNumber()));
        }
        PricingRequestPersistenceMapper.apply(request, row);
        entityManager.flush();
        return toDomain(row);
    }

    private PricingRequest toDomain(PricingRequestJpaEntity row) {
        return PricingRequestPersistenceMapper.toDomain(row);
    }
}
