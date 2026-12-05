package com.stockflow.chat.internal.domain;

import com.stockflow.common.domain.AggregateRepository;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for {@link InternalRequest} (CHAT-HOP-DONG D4). */
public interface InternalRequestRepository extends AggregateRepository<InternalRequest, UUID> {

    /**
     * Reads the question under its row lock and refreshes it. Taken after its conversation's lock (the chat's lock
     * order, {@code chat/package-info.java}).
     */
    Optional<InternalRequest> findByIdForUpdate(UUID id);

    /** The conversation's questions, the newest first. */
    List<InternalRequest> ofConversation(UUID conversationId);

    /** The conversation's open questions under their row locks, in id order (the order they are locked in). */
    List<InternalRequest> openOfForUpdate(UUID conversationId);

    /** Whether the conversation has an open question. */
    boolean hasOpen(UUID conversationId);

    /** Whether {@code assigneeId} already has an open question in the conversation ({@code uk_internal_request_open}). */
    boolean hasOpen(UUID conversationId, UUID assigneeId);

    /** Per conversation of {@code conversationIds} that has any: its oldest open question. One statement. */
    Map<UUID, InternalRequest> oldestOpenOf(Collection<UUID> conversationIds);

    /** Per conversation of {@code conversationIds}: how many questions are open. One statement. */
    Map<UUID, Long> openCounts(Collection<UUID> conversationIds);

    /**
     * The questions asked of, by or either way of {@code userId} ({@code side}), of a status or any, the one changed
     * last first (SORT-COL-0303).
     */
    Slice<InternalRequest> of(UUID userId, InternalRequestSide side, InternalRequestStatus status, int page, int size);

    /** How many questions are open for {@code assigneeId}. */
    long openAssignedTo(UUID assigneeId);
}
