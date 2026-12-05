package com.stockflow.chat.internal.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.chat.internal.domain.DealTag;
import com.stockflow.chat.internal.domain.ReadScope;
import com.stockflow.chat.internal.domain.Slice;
import com.stockflow.chat.internal.entity.MessageAttachmentJpaEntity;
import com.stockflow.chat.internal.entity.MessageJpaEntity;
import com.stockflow.common.id.Identifiers;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Implements the {@link ChatMessageRepository} port. Every read takes the {@link Audience} and passes its visibilities
 * to the query: the filter that keeps internal notes from customers (16 BR-07) lives here and nowhere else.
 *
 * <p>A page of messages is three statements however long it is: the messages, their files, their mentions.</p>
 */
@Repository
class ChatMessageRepositoryAdapter implements ChatMessageRepository {

    private final MessageJpaRepository messages;
    private final MessageAttachmentJpaRepository attachments;
    private final ObjectMapper json;

    @PersistenceContext
    private EntityManager entityManager;

    ChatMessageRepositoryAdapter(MessageJpaRepository messages, MessageAttachmentJpaRepository attachments,
                                 ObjectMapper json) {
        this.messages = messages;
        this.attachments = attachments;
        this.json = json;
    }

    @Override
    public ChatMessage save(ChatMessage message) {
        Optional<MessageJpaEntity> existing = messages.findById(message.id());
        MessageJpaEntity entity = existing.orElseGet(() -> new MessageJpaEntity(message.id(),
                message.conversationId(), message.seq(), message.kind(), message.visibility(), message.senderType(),
                message.senderId(), message.clientMessageId(), message.contextId(),
                message.card() == null ? null : message.card().kind(), message.sentAt()));
        if (existing.isEmpty()) {
            entity.quoting(message.replyToId());
        }
        DealTag deal = message.deal();
        entity.tag(deal == null ? null : deal.quoteId(), deal == null ? null : deal.orderId(),
                deal != null && deal.design());
        ChatMessage.Card card = message.card();
        entity.apply(message.body(), message.editedAt(), card == null ? null : parse(card.payloadJson()),
                card == null ? null : card.state(), card == null ? null : card.updatedAt(), message.deletedAt(),
                message.deletedBy());
        MessageJpaEntity saved = messages.saveAndFlush(entity);
        if (existing.isEmpty()) {
            attachments.saveAllAndFlush(message.attachments().stream().map(a -> new MessageAttachmentJpaEntity(a.id(),
                    message.id(), message.kind(), a.fileKey(), a.originalName(), a.contentType(), a.sizeBytes(),
                    a.sha256(), a.width(), a.height(), a.uploadedBy())).toList());
            for (UUID user : message.mentions()) {
                entityManager.createNativeQuery("""
                                insert into chat.message_mention (id, message_id, message_kind, user_id, created_at)
                                values (:id, :message, 'INTERNAL_NOTE', :user, :at)""")
                        .setParameter("id", Identifiers.newId()).setParameter("message", message.id())
                        .setParameter("user", user).setParameter("at", message.sentAt()).executeUpdate();
            }
        }
        return toDomain(List.of(saved)).get(0);
    }

    @Override
    public Optional<ChatMessage> findById(UUID id, Audience audience) {
        return messages.findVisible(id, audience.sees()).map(m -> toDomain(List.of(m)).get(0));
    }

    @Override
    public Optional<ChatMessage> findByAttachment(UUID attachmentId, Audience audience) {
        return attachments.findById(attachmentId).flatMap(a -> findById(a.getMessageId(), audience));
    }

    @Override
    public Optional<ChatMessage> findByClientMessageId(UUID conversationId, String clientMessageId) {
        if (clientMessageId == null) {
            return Optional.empty();
        }
        return messages.findByConversationIdAndClientMessageId(conversationId, clientMessageId)
                .map(m -> toDomain(List.of(m)).get(0));
    }

    @Override
    public List<ChatMessage> before(UUID conversationId, Audience audience, Long beforeSeq, int limit) {
        return toDomain(messages.before(conversationId, audience.sees(), beforeSeq == null ? Long.MAX_VALUE : beforeSeq,
                PageRequest.of(0, limit)));
    }

    @Override
    public List<ChatMessage> after(UUID conversationId, Audience audience, long afterSeq, int limit) {
        return toDomain(messages.after(conversationId, audience.sees(), afterSeq, PageRequest.of(0, limit)));
    }

    @Override
    public List<ChatMessage> before(UUID conversationId, Audience audience, Long beforeSeq, int limit, DealTag only) {
        if (only == null) {
            return before(conversationId, audience, beforeSeq, limit);
        }
        long before = beforeSeq == null ? Long.MAX_VALUE : beforeSeq;
        return toDomain(only.design()
                ? messages.beforeOfDesign(conversationId, audience.sees(), before, PageRequest.of(0, limit))
                : messages.beforeOfDeal(conversationId, audience.sees(), before, only.dealKey(),
                        PageRequest.of(0, limit)));
    }

    @Override
    public List<ChatMessage> after(UUID conversationId, Audience audience, long afterSeq, int limit, DealTag only) {
        if (only == null) {
            return after(conversationId, audience, afterSeq, limit);
        }
        return toDomain(only.design()
                ? messages.afterOfDesign(conversationId, audience.sees(), afterSeq, PageRequest.of(0, limit))
                : messages.afterOfDeal(conversationId, audience.sees(), afterSeq, only.dealKey(),
                        PageRequest.of(0, limit)));
    }

    @Override
    public Map<UUID, ChatMessage> findAll(Collection<UUID> ids, Audience audience) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        return toDomain(messages.findAllVisible(ids, audience.sees())).stream()
                .collect(Collectors.toMap(ChatMessage::id, m -> m));
    }

    @Override
    public List<TagCount> tagCounts(UUID conversationId, Audience audience) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        select m.deal_quote_id, m.deal_order_id, m.design_topic, count(*), max(m.seq)
                          from chat.message m
                         where m.conversation_id = :conversation and m.visibility in (:visible)
                         group by m.deal_quote_id, m.deal_order_id, m.design_topic""")
                .setParameter("conversation", conversationId).setParameter("visible", names(audience))
                .getResultList();
        return rows.stream().map(row -> new TagCount(DealTag.of((UUID) row[0], (UUID) row[1], (Boolean) row[2]),
                ((Number) row[3]).longValue(), ((Number) row[4]).longValue())).toList();
    }

    @Override
    public List<ChatMessage> cardsIn(UUID conversationId, CardKind kind) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        select m.id from chat.message m
                         where m.conversation_id = :conversation and m.card_kind = :kind
                           and m.card_state <> 'SUPERSEDED'
                         order by m.seq""")
                .setParameter("conversation", conversationId).setParameter("kind", kind.name()).getResultList();
        return ordered(ids);
    }

    @Override
    public Map<UUID, ChatMessage> lastOf(Collection<UUID> conversationIds, Audience audience) {
        if (conversationIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        select distinct on (m.conversation_id) m.id from chat.message m
                         where m.conversation_id in (:conversations) and m.visibility in (:visible)
                         order by m.conversation_id, m.seq desc""")
                .setParameter("conversations", conversationIds).setParameter("visible", names(audience))
                .getResultList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return toDomain(messages.findAllById(ids)).stream()
                .collect(Collectors.toMap(ChatMessage::conversationId, m -> m));
    }

    @Override
    public Map<UUID, ChatMessage> latestOpenCardOf(Collection<UUID> conversationIds) {
        if (conversationIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        select distinct on (m.conversation_id) m.id from chat.message m
                         where m.conversation_id in (:conversations) and m.card_state = 'OPEN'
                           and m.card_kind <> 'CSAT_SURVEY' and m.deleted_at is null
                         order by m.conversation_id, m.seq desc""")
                .setParameter("conversations", conversationIds).getResultList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return toDomain(messages.findAllById(ids)).stream()
                .collect(Collectors.toMap(ChatMessage::conversationId, m -> m));
    }

    @Override
    public Map<UUID, CardLocation> cardsNaming(UUID customerId, CardKind kind, String field,
                                               Collection<UUID> documentIds) {
        if (documentIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        // The key is named once, in the inner select: each bind of :field is its own parameter to Postgres, which then
        // cannot see that DISTINCT ON and ORDER BY name the same expression and refuses the statement.
        List<Object[]> rows = entityManager.createNativeQuery("""
                        select distinct on (k.document) k.document, k.conversation_id, k.id, k.seq
                          from (select m.card_payload ->> :field as document, m.conversation_id, m.id, m.seq,
                                       m.sent_at
                                  from chat.message m join chat.conversation c on c.id = m.conversation_id
                                 where c.customer_id = :customer and m.card_kind = :kind
                                   and m.card_state <> 'SUPERSEDED') k
                         where k.document in (:ids)
                         order by k.document, k.sent_at desc, k.id desc""")
                .setParameter("field", field).setParameter("customer", customerId).setParameter("kind", kind.name())
                .setParameter("ids", documentIds.stream().map(UUID::toString).toList()).getResultList();
        Map<UUID, CardLocation> found = new java.util.HashMap<>();
        for (Object[] row : rows) {
            found.put(UUID.fromString((String) row[0]), new CardLocation((UUID) row[1], (UUID) row[2],
                    ((Number) row[3]).longValue()));
        }
        return found;
    }

    @Override
    public Map<UUID, Long> unread(Collection<UUID> conversationIds, UUID readerId, Audience audience) {
        if (conversationIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        select m.conversation_id, count(*) from chat.message m
                          left join chat.participant_read r on r.conversation_id = m.conversation_id
                                                           and r.user_id = :reader
                         where m.conversation_id in (:conversations) and m.visibility in (:visible)
                           and m.seq > coalesce(r.last_read_seq, 0) and m.deleted_at is null
                           and (m.sender_id is null or m.sender_id <> :reader)
                         group by m.conversation_id""")
                .setParameter("conversations", conversationIds).setParameter("visible", names(audience))
                .setParameter("reader", readerId).getResultList();
        Map<UUID, Long> counts = new HashMap<>();
        rows.forEach(row -> counts.put((UUID) row[0], ((Number) row[1]).longValue()));
        return counts;
    }

    /** The staff's badge counts what {@code ConversationRepositoryAdapter}'s unread filter shows: the same predicate. */
    @Override
    public UnreadTotal unreadTotal(UUID readerId, Audience audience, UUID customerId, UUID assignedTo,
                                   ReadScope scope) {
        StringBuilder where = new StringBuilder(customerId != null ? "c.customer_id = :whose"
                : "c.assigned_agent_id = :whose");
        Map<String, Object> params = new HashMap<>();
        params.put("whose", customerId != null ? customerId : assignedTo);
        params.put("reader", readerId);
        params.put("visible", names(audience));
        ReadScopeSql.append(where, params, scope);
        jakarta.persistence.Query query = entityManager.createNativeQuery("""
                        select count(distinct m.conversation_id), count(*) from chat.message m
                          join chat.conversation c on c.id = m.conversation_id
                          left join chat.participant_read r on r.conversation_id = m.conversation_id
                                                           and r.user_id = :reader
                         where\s""" + where + """
                            and m.visibility in (:visible) and m.deleted_at is null
                           and m.seq > coalesce(r.last_read_seq, 0)
                           and (m.sender_id is null or m.sender_id <> :reader)""");
        params.forEach(query::setParameter);
        Object[] row = (Object[]) query.getSingleResult();
        return new UnreadTotal(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
    }

    /** Cards are found through the context they were posted with: the document is the context's foreign key. */
    @Override
    public List<ChatMessage> cardsAbout(ContextRef about, CardKind kind) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        select m.id from chat.message m
                          join chat.conversation_context x on x.id = m.context_id
                         where m.card_kind = :kind and x.kind = :aboutKind
                           and coalesce(x.product_id, x.customer_sku_id, x.design_id, x.design_project_id, x.quote_id,
                                        x.order_id, x.contract_id, x.production_order_id, x.einvoice_id) = :aboutId
                         order by m.sent_at desc, m.id desc""")
                .setParameter("kind", kind.name()).setParameter("aboutKind", about.kind().name())
                .setParameter("aboutId", about.id()).getResultList();
        return ordered(ids);
    }

    @Override
    public List<ChatMessage> cardsOf(UUID customerId, Collection<CardKind> kinds, Collection<CardState> states) {
        if (kinds.isEmpty() || states.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        select m.id from chat.message m join chat.conversation c on c.id = m.conversation_id
                         where c.customer_id = :customer and m.card_state in (:states) and m.card_kind in (:kinds)
                         order by m.sent_at desc, m.id desc""")
                .setParameter("customer", customerId)
                .setParameter("kinds", kinds.stream().map(Enum::name).toList())
                .setParameter("states", states.stream().map(Enum::name).toList()).getResultList();
        return ordered(ids);
    }

    /** {@code pg_advisory_xact_lock} returns void, hence the outer select; released at commit or rollback. */
    @Override
    public void lockCard(CardKind kind, UUID documentId) {
        entityManager.createNativeQuery("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0)))"
                + " AS locked").setParameter("key", "chat-card:" + kind.name() + ":" + documentId).getSingleResult();
    }

    @Override
    public List<ChatMessage> openCardsIn(UUID conversationId, CardKind kind) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        select m.id from chat.message m
                         where m.conversation_id = :conversation and m.card_state = 'OPEN' and m.card_kind = :kind
                         order by m.seq desc""")
                .setParameter("conversation", conversationId).setParameter("kind", kind.name()).getResultList();
        return ordered(ids);
    }

    /**
     * Full text with {@code unaccent} on both sides, so "bao gia" finds "báo giá" (Vietnamese is typed with and without
     * its marks), in the {@code simple} configuration - Postgres has no Vietnamese dictionary, and a syllable language
     * needs no stemming; plus a substring match for a word typed in part. Read as the audience may see: a note is the
     * staff's only (BR-07).
     */
    @Override
    public Slice<ChatMessage> search(String query, Audience audience, UUID customerId, UUID conversationId,
                                     ReadScope scope, int page, int size) {
        StringBuilder where = new StringBuilder(" ").append("""
                where m.deleted_at is null and m.body is not null and m.visibility in (:visible)
                   and (to_tsvector('simple', public.unaccent(m.body)) @@ plainto_tsquery('simple', public.unaccent(:q))
                        or lower(public.unaccent(m.body)) like lower(public.unaccent(:like)) escape '\\')""");
        Map<String, Object> params = new HashMap<>();
        params.put("visible", names(audience));
        params.put("q", query);
        params.put("like", "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        if (customerId != null) {
            where.append(" and c.customer_id = :customer");
            params.put("customer", customerId);
        }
        if (conversationId != null) {
            where.append(" and m.conversation_id = :conversation");
            params.put("conversation", conversationId);
        }
        ReadScopeSql.append(where, params, scope);
        String from = " from chat.message m join chat.conversation c on c.id = m.conversation_id";
        jakarta.persistence.Query select = entityManager.createNativeQuery("select m.id" + from + where
                + " order by m.sent_at desc, m.id desc limit :size offset :offset");
        jakarta.persistence.Query count = entityManager.createNativeQuery("select count(*)" + from + where);
        params.forEach((name, value) -> {
            select.setParameter(name, value);
            count.setParameter(name, value);
        });
        select.setParameter("size", size).setParameter("offset", (long) page * size);
        @SuppressWarnings("unchecked")
        List<UUID> ids = select.getResultList();
        return new Slice<>(ordered(ids), ((Number) count.getSingleResult()).longValue());
    }

    /** The messages of {@code ids}, in that order. */
    private List<ChatMessage> ordered(List<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<UUID, ChatMessage> byId = toDomain(messages.findAllById(ids)).stream()
                .collect(Collectors.toMap(ChatMessage::id, m -> m));
        return ids.stream().map(byId::get).filter(java.util.Objects::nonNull).toList();
    }

    private static List<String> names(Audience audience) {
        return audience.sees().stream().map(Enum::name).toList();
    }

    private List<ChatMessage> toDomain(List<MessageJpaEntity> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = rows.stream().map(MessageJpaEntity::getId).toList();
        Map<UUID, List<ChatMessage.Attachment>> files = new HashMap<>();
        attachments.findByMessageIdIn(ids).stream()
                .sorted(java.util.Comparator.comparing(MessageAttachmentJpaEntity::getId))
                .forEach(a -> files.computeIfAbsent(a.getMessageId(), k -> new ArrayList<>())
                        .add(new ChatMessage.Attachment(a.getId(), a.getFileKey(), a.getOriginalName(),
                                a.getContentType(), a.getSizeBytes(), a.getSha256(), a.getWidth(), a.getHeight(),
                                a.getUploadedBy())));
        Map<UUID, Set<UUID>> mentions = new HashMap<>();
        if (rows.stream().anyMatch(r -> r.getKind() == com.stockflow.chat.internal.domain.MessageKind.INTERNAL_NOTE)) {
            @SuppressWarnings("unchecked")
            List<Object[]> named = entityManager.createNativeQuery(
                            "select message_id, user_id from chat.message_mention where message_id in (:ids)")
                    .setParameter("ids", ids).getResultList();
            named.forEach(row -> mentions.computeIfAbsent((UUID) row[0], k -> new HashSet<>()).add((UUID) row[1]));
        }
        return rows.stream().map(m -> new ChatMessage(m.getId(), m.getConversationId(), m.getSeq(), m.getKind(),
                m.getVisibility(), m.getSenderType(), m.getSenderId(), m.getBody(), m.getClientMessageId(),
                m.getContextId(), m.getCardKind() == null ? null : new ChatMessage.Card(m.getCardKind(),
                        m.getCardPayload() == null ? "{}" : m.getCardPayload().toString(), m.getCardState(),
                        m.getCardUpdatedAt()), m.getSentAt(), m.getEditedAt(), m.getDeletedAt(), m.getDeletedBy(),
                mentions.getOrDefault(m.getId(), Set.of()), files.getOrDefault(m.getId(), List.of()),
                m.getReplyToId(), DealTag.of(m.getDealQuoteId(), m.getDealOrderId(), m.isDesignTopic()))).toList();
    }

    private JsonNode parse(String payloadJson) {
        if (payloadJson == null) {
            return null;
        }
        try {
            JsonNode node = json.readTree(payloadJson);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("A card's payload is a JSON object");
            }
            return node;
        } catch (JsonProcessingException malformed) {
            throw new IllegalArgumentException("A card's payload is a JSON object", malformed);
        }
    }
}
