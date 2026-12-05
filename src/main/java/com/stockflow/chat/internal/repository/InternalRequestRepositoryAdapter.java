package com.stockflow.chat.internal.repository;

import com.stockflow.chat.internal.domain.InternalRequest;
import com.stockflow.chat.internal.domain.InternalRequestRepository;
import com.stockflow.chat.internal.domain.InternalRequestSide;
import com.stockflow.chat.internal.domain.InternalRequestStatus;
import com.stockflow.chat.internal.domain.Slice;
import com.stockflow.chat.internal.entity.InternalRequestJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Implements the {@link InternalRequestRepository} port over {@code chat.internal_request}. */
@Repository
class InternalRequestRepositoryAdapter implements InternalRequestRepository {

    private final InternalRequestJpaRepository requests;

    @PersistenceContext
    private EntityManager entityManager;

    InternalRequestRepositoryAdapter(InternalRequestJpaRepository requests) {
        this.requests = requests;
    }

    @Override
    public Optional<InternalRequest> findById(UUID id) {
        return requests.findById(id).map(InternalRequestRepositoryAdapter::toDomain);
    }

    @Override
    public boolean existsById(UUID id) {
        return requests.existsById(id);
    }

    /** Native {@code for update}, then a refresh, as {@code ConversationRepositoryAdapter#findByIdForUpdate}. */
    @Override
    public Optional<InternalRequest> findByIdForUpdate(UUID id) {
        @SuppressWarnings("unchecked")
        List<UUID> locked = entityManager.createNativeQuery(
                        "select id from chat.internal_request where id = :id for update")
                .setParameter("id", id).getResultList();
        return locked.stream().findFirst().flatMap(requests::findById).map(entity -> {
            entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
            return toDomain(entity);
        });
    }

    @Override
    public InternalRequest save(InternalRequest request) {
        InternalRequest.Snapshot s = request.snapshot();
        InternalRequestJpaEntity entity = requests.findById(s.id()).orElseGet(() -> new InternalRequestJpaEntity(
                s.id(), s.askedBy(), s.assigneeId(), s.question(), s.questionMessageId(), s.askedAt()));
        entity.apply(s.conversationId(), s.contextId(), s.status(), s.answer(), s.answeredBy(), s.answeredAt(),
                s.answerMessageId(), s.withdrawnBy(), s.withdrawnAt(), s.withdrawnReason());
        return toDomain(requests.saveAndFlush(entity));
    }

    @Override
    public List<InternalRequest> ofConversation(UUID conversationId) {
        return requests.findByConversationIdOrderByAskedAtDescIdDesc(conversationId).stream()
                .map(InternalRequestRepositoryAdapter::toDomain).toList();
    }

    @Override
    public List<InternalRequest> openOfForUpdate(UUID conversationId) {
        @SuppressWarnings("unchecked")
        List<UUID> locked = entityManager.createNativeQuery("select id from chat.internal_request where"
                        + " conversation_id = :conversation and status = 'OPEN' order by id for update")
                .setParameter("conversation", conversationId).getResultList();
        return locked.stream().map(id -> requests.findById(id).map(entity -> {
            entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
            return toDomain(entity);
        }).orElseThrow()).toList();
    }

    @Override
    public boolean hasOpen(UUID conversationId) {
        return requests.existsByConversationIdAndStatus(conversationId, InternalRequestStatus.OPEN);
    }

    @Override
    public boolean hasOpen(UUID conversationId, UUID assigneeId) {
        return requests.existsByConversationIdAndAssigneeIdAndStatus(conversationId, assigneeId,
                InternalRequestStatus.OPEN);
    }

    @Override
    public Map<UUID, InternalRequest> oldestOpenOf(Collection<UUID> conversationIds) {
        if (conversationIds.isEmpty()) {
            return Map.of();
        }
        return requests.findByConversationIdInAndStatus(conversationIds, InternalRequestStatus.OPEN).stream()
                .map(InternalRequestRepositoryAdapter::toDomain)
                .collect(Collectors.toMap(InternalRequest::conversationId, Function.identity(),
                        (a, b) -> Comparator.comparing(InternalRequest::askedAt)
                                .thenComparing(InternalRequest::id).compare(a, b) <= 0 ? a : b));
    }

    @Override
    public Map<UUID, Long> openCounts(Collection<UUID> conversationIds) {
        if (conversationIds.isEmpty()) {
            return Map.of();
        }
        return requests.findByConversationIdInAndStatus(conversationIds, InternalRequestStatus.OPEN).stream()
                .collect(Collectors.groupingBy(InternalRequestJpaEntity::getConversationId, Collectors.counting()));
    }

    @Override
    public Slice<InternalRequest> of(UUID userId, InternalRequestSide side, InternalRequestStatus status, int page, int size) {
        String who = switch (side) {
            case ASSIGNED -> "r.assignee_id = :user";
            case ASKED -> "r.asked_by = :user";
            case ALL -> "(r.assignee_id = :user or r.asked_by = :user)";
        };
        String where = " where " + who + (status == null ? "" : " and r.status = :status");
        Map<String, Object> params = new HashMap<>();
        params.put("user", userId);
        if (status != null) {
            params.put("status", status.name());
        }
        Query select = entityManager.createNativeQuery("select r.id from chat.internal_request r" + where
                + " order by coalesce(r.last_modified_at, r.created_at) desc, r.id desc limit :size offset :offset");
        Query count = entityManager.createNativeQuery("select count(*) from chat.internal_request r" + where);
        params.forEach((name, value) -> {
            select.setParameter(name, value);
            count.setParameter(name, value);
        });
        select.setParameter("size", size).setParameter("offset", (long) page * size);
        @SuppressWarnings("unchecked")
        List<UUID> ids = select.getResultList();
        Map<UUID, InternalRequestJpaEntity> byId = requests.findAllById(ids).stream()
                .collect(Collectors.toMap(InternalRequestJpaEntity::getId, Function.identity()));
        List<InternalRequest> items = ids.stream().map(byId::get).filter(java.util.Objects::nonNull)
                .map(InternalRequestRepositoryAdapter::toDomain).toList();
        return new Slice<>(items, ((Number) count.getSingleResult()).longValue());
    }

    @Override
    public long openAssignedTo(UUID assigneeId) {
        return requests.countByAssigneeIdAndStatus(assigneeId, InternalRequestStatus.OPEN);
    }

    private static InternalRequest toDomain(InternalRequestJpaEntity e) {
        return InternalRequest.restore(new InternalRequest.Snapshot(e.getId(), e.getConversationId(), e.getAskedBy(),
                e.getAssigneeId(), e.getContextId(), e.getQuestion(), e.getQuestionMessageId(), e.getStatus(),
                e.getAskedAt(), e.getAnswer(), e.getAnsweredBy(), e.getAnsweredAt(), e.getAnswerMessageId(),
                e.getWithdrawnBy(), e.getWithdrawnAt(), e.getWithdrawnReason(), e.getVersion()));
    }
}
