package com.stockflow.chat.internal.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationContext;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.InboxFilter;
import com.stockflow.chat.internal.domain.LogEntry;
import com.stockflow.chat.internal.domain.ReadScope;
import com.stockflow.chat.internal.domain.Slice;
import com.stockflow.chat.internal.entity.ConversationContextJpaEntity;
import com.stockflow.chat.internal.entity.ConversationEventJpaEntity;
import com.stockflow.chat.internal.entity.ConversationJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Implements the {@link ConversationRepository} port: the conversation row, its contexts and its log.
 *
 * <p>The lists are native SQL, each one statement for the page and one for the count, because the queue's order
 * (the overdue first, BR-09) and the "about this document" filter are easier to state, and to index, in SQL
 * than in the criteria API. Each list returns ids in order and loads the rows by id.</p>
 */
@Repository
class ConversationRepositoryAdapter implements ConversationRepository {

    /** The ended statuses ({@code ConversationStatus#isEnded}), as SQL; shared with {@link ReadScopeSql}. */
    static final String ENDED = "('RESOLVED', 'AUTO_CLOSED', 'CLOSED')";
    /**
     * BR-09 in the queue: the first answer is late, or the resolution is (Conversation#firstResponseOverdueAt,
     * #resolutionOverdueAt). One predicate for the overdue filter and the order, so the two never disagree.
     */
    private static final String OVERDUE = "(c.status not in " + ENDED + " and ((c.first_responded_at is null"
            + " and c.first_response_due_at < :now) or c.resolution_due_at < :now))";
    /** The context row's document, whatever its kind: exactly one of these columns is set (ck_conversation_context_reference). */
    private static final String REFERENCE = "coalesce(x.product_id, x.customer_sku_id, x.design_id, x.design_project_id, "
            + "x.quote_id, x.order_id, x.contract_id, x.production_order_id, x.einvoice_id)";
    private static final String ABOUT = " and exists (select 1 from chat.conversation_context x where x.conversation_id"
            + " = c.id and x.kind = :aboutKind and " + REFERENCE + " = :aboutId)";

    /**
     * The staff reader has a message they have not read in the conversation: the predicate of the badge
     * ({@code ChatMessageRepositoryAdapter#unreadTotal}) - seen by the staff, not deleted, after their read marker,
     * sent by someone else - so the unread view and the badge count the same conversations.
     */
    private static final String UNREAD = " and exists (select 1 from chat.message m left join chat.participant_read r"
            + " on r.conversation_id = m.conversation_id and r.user_id = :unreadBy where m.conversation_id = c.id"
            + " and m.visibility in (:unreadVisible) and m.deleted_at is null and m.seq > coalesce(r.last_read_seq, 0)"
            + " and (m.sender_id is null or m.sender_id <> :unreadBy))";
    private static final List<String> STAFF_SEES = Audience.STAFF.sees().stream().map(Enum::name).toList();
    /**
     * An open conversation the reader answers for (assigned to them, or of a customer they own or cover) whose
     * customer's message nobody answered yet: {@code InboxFilter.AwaitingReply}, over {@code awaiting_reply_since}
     * (CHAT-HOP-DONG D12.1). Unanswered, not unread (F9): reading a conversation does not answer the customer.
     */
    private static final String AWAITING_REPLY = " and c.status not in " + ENDED + " and (c.assigned_agent_id ="
            + " :awaitingReader or c.customer_id = any(cast(:awaitingCustomers as uuid[])))"
            + " and c.awaiting_reply_since is not null";
    /**
     * A note mentions the reader after their read marker (D12.5, the mentions inbox): {@code chat.message_mention} of a
     * note not deleted, past {@code participant_read}.
     */
    private static final String MENTIONED = " and exists (select 1 from chat.message_mention mm join chat.message m"
            + " on m.id = mm.message_id left join chat.participant_read r on r.conversation_id = m.conversation_id and"
            + " r.user_id = :mentionedTo where mm.user_id = :mentionedTo and m.conversation_id = c.id and"
            + " m.deleted_at is null and m.seq > coalesce(r.last_read_seq, 0))";
    /** {@code Conversation#waitingOn} as SQL, one predicate per {@code WaitingOn} (D12.1). */
    private static final Map<Conversation.WaitingOn, String> WAITING_ON = Map.of(
            Conversation.WaitingOn.SALES_CLAIM, "c.status in ('NEW', 'QUEUED')",
            Conversation.WaitingOn.SALES, "(c.status in ('ASSIGNED', 'REOPENED') or (c.status = 'ACTIVE' and"
                    + " c.awaiting_reply_since is not null))",
            Conversation.WaitingOn.CUSTOMER, "c.status = 'WAITING_ON_CUSTOMER'",
            Conversation.WaitingOn.INTERNAL, "c.status = 'WAITING_ON_INTERNAL'",
            Conversation.WaitingOn.SUPERVISOR, "c.status = 'ESCALATED'",
            Conversation.WaitingOn.NONE, "(c.status in " + ENDED + " or (c.status = 'ACTIVE' and"
                    + " c.awaiting_reply_since is null))");
    /**
     * {@code Conversation#waitingOn}'s {@code since} as SQL (G6): the badge's time, so the longest-wait order and the
     * badge never disagree. Null - last in that order - for a conversation waiting on the customer or on nobody. The
     * oldest open internal question is the one {@code InternalRequestRepository#oldestOpenOf} gives the badge.
     * {@code ConversationWaitingOrderIntegrationTest} keeps the two in step.
     */
    static final String WAITING_SINCE = "case"
            + " when c.status in ('NEW', 'QUEUED') then least(c.awaiting_reply_since, coalesce(c.requeued_at,"
            + " c.created_at))"
            + " when c.status = 'ESCALATED' then coalesce(c.escalated_at, c.status_changed_at)"
            + " when c.status = 'WAITING_ON_INTERNAL' then coalesce((select min(ir.asked_at) from chat.internal_request"
            + " ir where ir.conversation_id = c.id and ir.status = 'OPEN'), c.status_changed_at)"
            + " when c.status in ('ASSIGNED', 'REOPENED') then coalesce(c.awaiting_reply_since, c.status_changed_at)"
            + " when c.status = 'ACTIVE' then c.awaiting_reply_since"
            + " end";
    private static final String PRIORITY = "(c.requeued_at is not null) desc, " + OVERDUE
            + " desc, coalesce(c.last_message_at, c.created_at) desc, c.id desc";

    private final ConversationJpaRepository conversations;
    private final ConversationContextJpaRepository contexts;
    private final ConversationEventJpaRepository events;
    private final ObjectMapper json;

    @PersistenceContext
    private EntityManager entityManager;

    ConversationRepositoryAdapter(ConversationJpaRepository conversations, ConversationContextJpaRepository contexts,
                                  ConversationEventJpaRepository events, ObjectMapper json) {
        this.conversations = conversations;
        this.contexts = contexts;
        this.events = events;
        this.json = json;
    }

    @Override
    public Optional<Conversation> findById(UUID id) {
        return conversations.findById(id).map(ConversationRepositoryAdapter::toDomain);
    }

    @Override
    public boolean existsById(UUID id) {
        return conversations.existsById(id);
    }

    /**
     * Native {@code select ... for update}, then a refresh: a plain {@code findById} would hand back the copy already in
     * the persistence context and the lock would guard a row the caller never re-read.
     */
    @Override
    public Optional<Conversation> findByIdForUpdate(UUID id) {
        @SuppressWarnings("unchecked")
        List<UUID> locked = entityManager.createNativeQuery("select id from chat.conversation where id = :id for update")
                .setParameter("id", id).getResultList();
        return locked.stream().findFirst().flatMap(conversations::findById).map(entity -> {
            entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
            return toDomain(entity);
        });
    }

    @Override
    public Conversation save(Conversation conversation) {
        Conversation.Snapshot s = conversation.snapshot();
        ConversationJpaEntity entity = conversations.findById(s.id()).orElseGet(() -> new ConversationJpaEntity(s.id(),
                s.customerId(), s.orderId(), s.subject(), s.openedByType(), s.openedBy(), s.continuedFromId(),
                s.projectId()));
        entity.apply(s.status(), s.assignedAgentId(), s.assignedAt(), s.statusChangedAt(), s.firstResponseDueAt(),
                s.firstRespondedAt(), s.firstResponseAlertedAt(), s.resolutionDueAt(), s.resolutionAlertedAt(),
                s.escalationReason(), s.escalatedToId(), s.resolvedAt(), s.resolvedBy(), s.autoClosedAt(),
                s.closedAt(), s.reopenUntil(), s.lastCustomerMessageAt(), s.lastMessageAt(), s.lastMessageSeq(),
                s.csatScore(), s.csatComment(), s.csatSubmittedAt(), s.mergedIntoId(), s.requeuedAt(),
                s.awaitingReplySince(), s.escalatedAt(), s.snoozedUntil(), s.snoozedBy(), s.mergedAt(), s.mergedBy());
        ConversationJpaEntity saved = conversations.saveAndFlush(entity);
        // The stamp auditing gave the row at this flush, as the database keeps it, so the views built from `conversation`
        // carry the sort key the queue is ordered by and a client can place the row without guessing.
        conversation.stamped(storedStamp(s.id()));
        return toDomain(saved);
    }

    @Override
    public void saveAlerts(Conversation conversation) {
        Conversation.Snapshot s = conversation.snapshot();
        // Native, so auditing never sees an update: last_modified_at and version stay as they are.
        entityManager.createNativeQuery("update chat.conversation set first_response_alerted_at = :first,"
                        + " resolution_alerted_at = :resolution where id = :id")
                .setParameter("first", s.firstResponseAlertedAt()).setParameter("resolution", s.resolutionAlertedAt())
                .setParameter("id", s.id()).executeUpdate();
    }

    @Override
    public void touch(Conversation conversation, Instant at) {
        ConversationJpaEntity entity = conversations.findById(conversation.id()).orElseThrow();
        entity.touchedAt(at);
        conversations.saveAndFlush(entity);
        conversation.stamped(storedStamp(conversation.id()));
    }

    /**
     * {@code last_modified_at} as the row holds it after the flush. Read back rather than derived from the entity: the
     * JVM clock can carry nanoseconds (Linux), and the driver ROUNDS them to the column's microseconds while
     * {@code truncatedTo(MICROS)} cuts them, so a derived value is one microsecond early about half the time - and a
     * client given that key places the row a hair off the server's order.
     */
    private Instant storedStamp(UUID id) {
        Object value = entityManager.createNativeQuery("select last_modified_at from chat.conversation where id = :id")
                .setParameter("id", id).getSingleResult();
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (value instanceof java.sql.Timestamp ts) {
            return ts.toInstant();
        }
        return null;
    }

    /** With no {@code ref}: the newest open general conversation (D3), whatever was attached to it later. */
    @Override
    public Optional<Conversation> findOpenAbout(UUID customerId, ContextRef ref) {
        String about = ref == null ? " and c.general" : ABOUT;
        Query query = entityManager.createNativeQuery("select c.id from chat.conversation c where c.customer_id = "
                        + ":customer and c.status not in " + ENDED + about + " order by c.created_at desc, c.id desc"
                        + " limit 1")
                .setParameter("customer", customerId);
        if (ref != null) {
            query.setParameter("aboutKind", ref.kind().name()).setParameter("aboutId", ref.id());
        }
        @SuppressWarnings("unchecked")
        List<UUID> found = query.getResultList();
        return found.stream().findFirst().flatMap(this::findById);
    }

    @Override
    public Optional<Conversation> findOpenOfProject(UUID customerId, UUID projectId) {
        Query query = entityManager.createNativeQuery("select c.id from chat.conversation c where c.customer_id ="
                + " :customer and c.status not in " + ENDED
                + (projectId == null ? " and c.project_id is null" : " and c.project_id = :project")
                + " order by c.created_at desc, c.id desc limit 1").setParameter("customer", customerId);
        if (projectId != null) {
            query.setParameter("project", projectId);
        }
        @SuppressWarnings("unchecked")
        List<UUID> found = query.getResultList();
        return found.stream().findFirst().flatMap(this::findById);
    }

    /** The predicates of {@link #inbox} for each tab, as FILTERs of one count over the reader's open conversations. */
    @Override
    public InboxCounts inboxCounts(ReadScope scope, UUID reader, Instant now) {
        String hide = "(c.snoozed_by is null or c.snoozed_by <> :mentionedTo)";
        String mine = "c.assigned_agent_id = :mentionedTo and " + hide;
        StringBuilder where = new StringBuilder(" where c.status not in " + ENDED);
        Map<String, Object> params = new HashMap<>();
        ReadScopeSql.append(where, params, scope);
        Query count = entityManager.createNativeQuery("select"
                + " count(*) filter (where " + mine + "),"
                + " count(*) filter (where " + mine + " and " + WAITING_ON.get(Conversation.WaitingOn.SALES) + "),"
                + " count(*) filter (where c.status in ('NEW', 'QUEUED') and c.assigned_agent_id is null and " + hide
                + "),"
                + " count(*) filter (where " + OVERDUE + " and " + hide + "),"
                + " count(*) filter (where true" + MENTIONED + " and " + hide + "),"
                + " count(*) filter (where c.snoozed_by = :mentionedTo),"
                + " count(*) filter (where c.status = 'ESCALATED' and c.escalated_to_id = :mentionedTo and " + hide
                + ")"
                + " from chat.conversation c" + where);
        params.forEach(count::setParameter);
        count.setParameter("mentionedTo", reader).setParameter("now", now);
        Object[] row = (Object[]) count.getSingleResult();
        long[] n = new long[row.length];
        for (int i = 0; i < row.length; i++) {
            n[i] = ((Number) row[i]).longValue();
        }
        return new InboxCounts(n[0], n[1], n[2], n[3], n[4], n[5], n[6]);
    }

    /** {@code pg_advisory_xact_lock} returns void, hence the outer select; released at commit or rollback. */
    @Override
    public void lockOpening(UUID customerId) {
        entityManager.createNativeQuery("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0)))"
                + " AS locked").setParameter("key", "chat-open:" + customerId).getSingleResult();
    }

    @Override
    public List<Conversation> mergedInto(UUID targetId) {
        @SuppressWarnings("unchecked")
        List<UUID> found = entityManager.createNativeQuery("select c.id from chat.conversation c where"
                        + " c.merged_into_id = :target order by c.merged_at, c.id")
                .setParameter("target", targetId).getResultList();
        return load(found);
    }

    @Override
    public List<UUID> snoozeDue(Instant now, int limit) {
        return ids("""
                select c.id from chat.conversation c
                 where c.snoozed_until <= :at
                 order by c.snoozed_until, c.id limit :limit""", now, limit);
    }

    @Override
    public Slice<Conversation> ofCustomer(UUID customerId, ContextRef about, ReadScope scope, int page, int size) {
        return ofCustomer(customerId, about, null, scope, false, page, size);
    }

    @Override
    public Slice<Conversation> ofCustomer(UUID customerId, ContextRef about, UUID projectId, ReadScope scope,
                                          boolean generalFirst, int page, int size) {
        StringBuilder where = new StringBuilder(" where c.customer_id = :customer");
        Map<String, Object> params = new HashMap<>();
        params.put("customer", customerId);
        if (projectId != null) {
            where.append(" and c.project_id = :project");
            params.put("project", projectId);
        }
        about(where, params, about);
        ReadScopeSql.append(where, params, scope);
        String first = generalFirst ? "(c.project_id is null and c.status not in " + ENDED + ") desc, " : "";
        return slice(where.toString(), " order by " + first
                + "coalesce(c.last_message_at, c.created_at) desc, c.id desc", params, page, size);
    }

    @Override
    public Slice<Conversation> inbox(InboxFilter filter, Instant now, int page, int size) {
        StringBuilder where = new StringBuilder(" where c.status in (:statuses)");
        Map<String, Object> params = new HashMap<>();
        params.put("statuses", filter.statuses().stream().map(Enum::name).toList());
        params.put("now", now);
        if (filter.assignedTo() != null) {
            where.append(" and c.assigned_agent_id = :agent");
            params.put("agent", filter.assignedTo());
        }
        if (filter.unassigned()) {
            where.append(" and c.assigned_agent_id is null");
        }
        if (filter.overdue()) {
            where.append(" and ").append(OVERDUE);
        }
        if (filter.customerId() != null) {
            where.append(" and c.customer_id = :customer");
            params.put("customer", filter.customerId());
        }
        if (filter.projectId() != null) {
            where.append(" and c.project_id = :project");
            params.put("project", filter.projectId());
        }
        about(where, params, filter.about());
        ReadScopeSql.append(where, params, filter.scope());
        if (filter.unreadBy() != null) {
            where.append(UNREAD);
            params.put("unreadBy", filter.unreadBy());
            params.put("unreadVisible", STAFF_SEES);
        }
        if (filter.awaiting() != null) {
            where.append(AWAITING_REPLY);
            params.put("awaitingReader", filter.awaiting().reader());
            params.put("awaitingCustomers", ReadScopeSql.array(filter.awaiting().customers()));
        }
        if (filter.snoozed() == InboxFilter.Snoozed.EXCLUDE) {
            where.append(" and (c.snoozed_by is null or c.snoozed_by <> :snoozeViewer)");
            params.put("snoozeViewer", filter.viewer());
        } else if (filter.snoozed() == InboxFilter.Snoozed.ONLY) {
            where.append(" and c.snoozed_by = :snoozeViewer");
            params.put("snoozeViewer", filter.viewer());
        }
        if (filter.mentionedTo() != null) {
            where.append(MENTIONED);
            params.put("mentionedTo", filter.mentionedTo());
        }
        if (!filter.waitingOn().isEmpty()) {
            where.append(filter.waitingOn().stream().sorted().map(WAITING_ON::get)
                    .collect(Collectors.joining(" or ", " and (", ")")));
        }
        if (filter.escalatedTo() != null) {
            where.append(" and c.status = 'ESCALATED' and c.escalated_to_id = :escalatedTo");
            params.put("escalatedTo", filter.escalatedTo());
        }
        String order = switch (filter.sort()) {
            case UPDATED -> "coalesce(c.last_modified_at, c.created_at) desc, c.id desc";
            case PRIORITY -> PRIORITY;
            case WAITING_LONGEST -> WAITING_SINCE + " asc nulls last, " + PRIORITY;
            case RECENT -> "coalesce(c.last_message_at, c.created_at) desc, c.id desc";
        };
        return slice(where.toString(), " order by " + order, params, page, size);
    }

    @Override
    public List<Conversation> findAllById(Collection<UUID> ids) {
        return ids.isEmpty() ? List.of() : load(List.copyOf(new java.util.LinkedHashSet<>(ids)));
    }

    @Override
    public List<Conversation> about(ContextRef ref, int limit) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("select c.id from chat.conversation c where true" + ABOUT
                        + " order by c.created_at desc, c.id desc limit :limit")
                .setParameter("aboutKind", ref.kind().name()).setParameter("aboutId", ref.id())
                .setParameter("limit", limit).getResultList();
        return load(ids);
    }

    @Override
    public List<ConversationContext> contextsOf(UUID conversationId) {
        return contexts.findByConversationIdOrderByAttachedAtAscIdAsc(conversationId).stream()
                .map(ConversationRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Map<UUID, List<ConversationContext>> contextsOf(Collection<UUID> conversationIds) {
        if (conversationIds.isEmpty()) {
            return Map.of();
        }
        return contexts.findByConversationIdIn(conversationIds).stream()
                .sorted(java.util.Comparator.comparing(ConversationContextJpaEntity::getAttachedAt)
                        .thenComparing(ConversationContextJpaEntity::getId))
                .map(ConversationRepositoryAdapter::toDomain)
                .collect(Collectors.groupingBy(ConversationContext::conversationId, LinkedHashMap::new,
                        Collectors.toList()));
    }

    @Override
    public Optional<ConversationContext> findContext(UUID conversationId, ContextRef ref) {
        return contextsOf(conversationId).stream().filter(c -> c.ref().equals(ref)).findFirst();
    }

    @Override
    public Optional<ConversationContext> findContext(UUID conversationId, UUID contextId) {
        return contexts.findById(contextId).filter(c -> c.getConversationId().equals(conversationId))
                .map(ConversationRepositoryAdapter::toDomain);
    }

    @Override
    public ConversationContext attach(ConversationContext context) {
        return toDomain(contexts.saveAndFlush(new ConversationContextJpaEntity(context.id(), context.conversationId(),
                context.ref().kind(), context.ref().id(), context.primary(), context.attachedBy(),
                context.attachedAt())));
    }

    @Override
    public void append(List<LogEntry> entries) {
        if (entries.isEmpty()) {
            return;
        }
        events.saveAllAndFlush(entries.stream().map(e -> new ConversationEventJpaEntity(e.id(), e.conversationId(),
                e.type(), e.actorType(), e.actorId(), e.at(), e.from(), e.to(), e.contextId(), e.messageId(),
                e.targetUserId(), e.note(), parse(e.detailJson()))).toList());
    }

    @Override
    public List<LogEntry> logOf(UUID conversationId) {
        return events.findByConversationIdOrderByOccurredAtAscIdAsc(conversationId).stream()
                .map(e -> new LogEntry(e.getId(), e.getConversationId(), e.getType(), e.getActorType(), e.getActorId(),
                        e.getOccurredAt(), e.getFromStatus(), e.getToStatus(), e.getContextId(), e.getMessageId(),
                        e.getTargetUserId(), e.getNote(), e.getDetail() == null ? null : e.getDetail().toString()))
                .toList();
    }

    @Override
    public Optional<Conversation> newestOpenOf(UUID customerId) {
        @SuppressWarnings("unchecked")
        List<UUID> found = entityManager.createNativeQuery("select c.id from chat.conversation c where c.customer_id ="
                        + " :customer and c.status not in " + ENDED
                        + " order by coalesce(c.last_message_at, c.created_at) desc, c.id desc limit 1")
                .setParameter("customer", customerId).getResultList();
        return found.stream().findFirst().flatMap(this::findById);
    }

    @Override
    public List<UUID> openOf(UUID customerId) {
        @SuppressWarnings("unchecked")
        List<UUID> found = entityManager.createNativeQuery("select c.id from chat.conversation c where c.customer_id ="
                        + " :customer and c.status not in " + ENDED + " order by c.id")
                .setParameter("customer", customerId).getResultList();
        return found;
    }

    @Override
    public List<UUID> openAssignedTo(UUID agentId) {
        @SuppressWarnings("unchecked")
        List<UUID> found = entityManager.createNativeQuery("select c.id from chat.conversation c where"
                        + " c.assigned_agent_id = :agent and c.status not in " + ENDED + " order by c.id")
                .setParameter("agent", agentId).getResultList();
        return found;
    }

    /** The overdue count uses {@link #OVERDUE}, the queue's own predicate, so the board and the queue agree. */
    @Override
    public List<AgentLoad> openLoad(Instant now) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("select c.assigned_agent_id, count(*), count(*) filter"
                        + " (where " + OVERDUE + ") from chat.conversation c where c.assigned_agent_id is not null and"
                        + " c.status not in " + ENDED + " group by c.assigned_agent_id")
                .setParameter("now", now).getResultList();
        return rows.stream().map(r -> new AgentLoad((UUID) r[0], ((Number) r[1]).longValue(),
                ((Number) r[2]).longValue())).toList();
    }

    @Override
    public boolean recordOwnerChangeApplied(UUID customerId, Instant changedAt, UUID toUserId, Instant now) {
        return entityManager.createNativeQuery("insert into chat.sales_owner_change_applied (customer_id, changed_at,"
                        + " to_user_id, applied_at) values (:customer, :changedAt, :to, :now) on conflict do nothing")
                .setParameter("customer", customerId).setParameter("changedAt", changedAt)
                .setParameter("to", toUserId).setParameter("now", now).executeUpdate() == 1;
    }

    @Override
    public List<UUID> firstResponseOverdueUnalerted(Instant now, int limit) {
        return ids("""
                select c.id from chat.conversation c
                 where c.first_responded_at is null and c.first_response_alerted_at is null
                   and c.first_response_due_at < :at and c.status not in""" + " " + ENDED + """
                 order by c.first_response_due_at, c.id limit :limit""", now, limit);
    }

    @Override
    public List<UUID> resolutionOverdueUnalerted(Instant now, int limit) {
        return ids("""
                select c.id from chat.conversation c
                 where c.resolution_alerted_at is null and c.resolution_due_at < :at
                   and c.status not in""" + " " + ENDED + """
                 order by c.resolution_due_at, c.id limit :limit""", now, limit);
    }

    @Override
    public List<UUID> waitingOnCustomerSince(Instant silentSince, int limit) {
        return ids("""
                select c.id from chat.conversation c
                 where c.status = 'WAITING_ON_CUSTOMER' and c.status_changed_at < :at
                 order by c.status_changed_at, c.id limit :limit""", silentSince, limit);
    }

    @Override
    public List<UUID> pastReopenWindow(Instant now, int limit) {
        return ids("""
                select c.id from chat.conversation c
                 where c.status in ('RESOLVED', 'AUTO_CLOSED') and c.reopen_until <= :at
                 order by c.reopen_until, c.id limit :limit""", now, limit);
    }

    @Override
    public List<ConversationFacts> openedBetween(Instant from, Instant to, UUID agentId, int limit) {
        Query query = entityManager.createNativeQuery("""
                        select c.id, c.assigned_agent_id, c.created_at, c.first_responded_at,
                               c.first_response_alerted_at, c.resolved_at, c.csat_score
                          from chat.conversation c
                         where c.created_at >= :from and c.created_at < :to
                           and c.merged_into_id is null""" + (agentId == null ? ""
                        : " and c.assigned_agent_id = :agent") + " order by c.created_at, c.id limit :limit")
                .setParameter("from", from).setParameter("to", to).setParameter("limit", limit);
        if (agentId != null) {
            query.setParameter("agent", agentId);
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = query.getResultList();
        return rows.stream().map(r -> new ConversationFacts((UUID) r[0], (UUID) r[1], instant(r[2]), instant(r[3]),
                instant(r[4]), instant(r[5]), r[6] == null ? null : ((Number) r[6]).intValue())).toList();
    }

    private List<UUID> ids(String sql, Instant at, int limit) {
        @SuppressWarnings("unchecked")
        List<UUID> found = entityManager.createNativeQuery(sql).setParameter("at", at).setParameter("limit", limit)
                .getResultList();
        return found;
    }

    /** A timestamptz column as the native query hands it back (Instant, OffsetDateTime or Timestamp by driver). */
    private static Instant instant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof java.time.OffsetDateTime offset) {
            return offset.toInstant();
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant();
        }
        throw new IllegalStateException("Not a timestamp: " + value.getClass());
    }

    private void about(StringBuilder where, Map<String, Object> params, ContextRef about) {
        if (about != null) {
            where.append(ABOUT);
            params.put("aboutKind", about.kind().name());
            params.put("aboutId", about.id());
        }
    }

    private Slice<Conversation> slice(String where, String order, Map<String, Object> params, int page, int size) {
        Query select = entityManager.createNativeQuery("select c.id from chat.conversation c" + where + order
                + " limit :size offset :offset");
        Query count = entityManager.createNativeQuery("select count(*) from chat.conversation c" + where);
        // `now` is bound up front for the OVERDUE filter and the PRIORITY order; a query that uses neither (sort UPDATED or
        // RECENT, no overdue filter) has no `:now`, and binding a parameter the query lacks fails.
        params.forEach((name, value) -> {
            if (!"now".equals(name) || (where + order).contains(":now")) {
                select.setParameter(name, value);
            }
            if (!"now".equals(name) || where.contains(":now")) {
                count.setParameter(name, value);
            }
        });
        select.setParameter("size", size).setParameter("offset", (long) page * size);
        @SuppressWarnings("unchecked")
        List<UUID> ids = select.getResultList();
        long total = ((Number) count.getSingleResult()).longValue();
        return new Slice<>(load(ids), total);
    }

    private List<Conversation> load(List<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<UUID, ConversationJpaEntity> byId = conversations.findAllById(ids).stream()
                .collect(Collectors.toMap(ConversationJpaEntity::getId, Function.identity()));
        return ids.stream().map(byId::get).filter(java.util.Objects::nonNull)
                .map(ConversationRepositoryAdapter::toDomain).toList();
    }

    private JsonNode parse(String detailJson) {
        if (detailJson == null) {
            return null;
        }
        try {
            return json.readTree(detailJson);
        } catch (JsonProcessingException malformed) {
            throw new IllegalArgumentException("A log line's detail is a JSON object", malformed);
        }
    }

    private static ConversationContext toDomain(ConversationContextJpaEntity e) {
        return new ConversationContext(e.getId(), e.getConversationId(), new ContextRef(e.getKind(), e.getReference()),
                e.isPrimary(), e.getAttachedBy(), e.getAttachedAt());
    }

    private static Conversation toDomain(ConversationJpaEntity e) {
        return Conversation.restore(new Conversation.Snapshot(e.getId(), e.getCustomerId(), e.getOrderId(),
                e.getSubject(), e.getStatus(), e.getOpenedByType(), e.getOpenedBy(), e.getAssignedAgentId(),
                e.getAssignedAt(), e.getStatusChangedAt(), e.getFirstResponseDueAt(), e.getFirstRespondedAt(),
                e.getFirstResponseAlertedAt(), e.getResolutionDueAt(), e.getResolutionAlertedAt(),
                e.getEscalationReason(), e.getEscalatedToId(), e.getResolvedAt(), e.getResolvedBy(),
                e.getAutoClosedAt(), e.getClosedAt(), e.getReopenUntil(), e.getLastCustomerMessageAt(),
                e.getLastMessageAt(), e.getLastMessageSeq(),
                e.getCsatScore() == null ? null : e.getCsatScore().intValue(), e.getCsatComment(),
                e.getCsatSubmittedAt(), e.getContinuedFromId(), e.getMergedIntoId(), e.getRequeuedAt(),
                e.getProjectId(), e.getAwaitingReplySince(), e.getEscalatedAt(), e.getSnoozedUntil(), e.getSnoozedBy(),
                e.getMergedAt(), e.getMergedBy(), e.getCreatedAt(), e.getLastModifiedAt(), e.getVersion()));
    }
}
