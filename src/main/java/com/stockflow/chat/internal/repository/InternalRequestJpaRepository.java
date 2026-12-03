package com.stockflow.chat.internal.repository;

import com.stockflow.chat.internal.domain.InternalRequestStatus;
import com.stockflow.chat.internal.entity.InternalRequestJpaEntity;
import com.stockflow.common.persistence.BaseJpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Spring Data repository for {@link InternalRequestJpaEntity}. */
interface InternalRequestJpaRepository extends BaseJpaRepository<InternalRequestJpaEntity> {

    List<InternalRequestJpaEntity> findByConversationIdOrderByAskedAtDescIdDesc(UUID conversationId);

    List<InternalRequestJpaEntity> findByConversationIdInAndStatus(Collection<UUID> conversationIds,
                                                                    InternalRequestStatus status);

    boolean existsByConversationIdAndStatus(UUID conversationId, InternalRequestStatus status);

    boolean existsByConversationIdAndAssigneeIdAndStatus(UUID conversationId, UUID assigneeId,
                                                         InternalRequestStatus status);

    long countByAssigneeIdAndStatus(UUID assigneeId, InternalRequestStatus status);
}
