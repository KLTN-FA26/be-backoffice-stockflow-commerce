package com.stockflow.chat.internal.repository;

import com.stockflow.chat.internal.domain.MessageKind;
import com.stockflow.chat.internal.domain.SenderType;
import com.stockflow.chat.internal.domain.Visibility;
import com.stockflow.chat.internal.entity.MessageJpaEntity;
import com.stockflow.common.persistence.BaseJpaRepository;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Spring Data repository for {@link MessageJpaEntity}. Every finder that reads messages for someone takes the
 * visibilities they may see: there is no finder here that a careless caller could use to read internal notes for a
 * customer by accident, apart from the retry lookup, which the adapter guards.
 */
interface MessageJpaRepository extends BaseJpaRepository<MessageJpaEntity> {

    @Query("select m from MessageJpaEntity m where m.id = :id and m.visibility in :visible")
    Optional<MessageJpaEntity> findVisible(@Param("id") UUID id, @Param("visible") Collection<Visibility> visible);

    Optional<MessageJpaEntity> findByConversationIdAndClientMessageId(UUID conversationId, String clientMessageId);

    @Query("""
            select m from MessageJpaEntity m
             where m.conversationId = :conversation and m.visibility in :visible and m.seq < :before
             order by m.seq desc""")
    List<MessageJpaEntity> before(@Param("conversation") UUID conversationId,
                                  @Param("visible") Collection<Visibility> visible, @Param("before") long beforeSeq,
                                  Pageable page);

    @Query("""
            select m from MessageJpaEntity m
             where m.conversationId = :conversation and m.visibility in :visible and m.seq > :after
             order by m.seq asc""")
    List<MessageJpaEntity> after(@Param("conversation") UUID conversationId,
                                 @Param("visible") Collection<Visibility> visible, @Param("after") long afterSeq,
                                 Pageable page);

    /** {@link #before} of one deal (chat by deal): the key is its quote's or its order's id, so either column. */
    @Query("""
            select m from MessageJpaEntity m
             where m.conversationId = :conversation and m.visibility in :visible and m.seq < :before
               and (m.dealQuoteId = :deal or m.dealOrderId = :deal)
             order by m.seq desc""")
    List<MessageJpaEntity> beforeOfDeal(@Param("conversation") UUID conversationId,
                                        @Param("visible") Collection<Visibility> visible,
                                        @Param("before") long beforeSeq, @Param("deal") UUID deal, Pageable page);

    @Query("""
            select m from MessageJpaEntity m
             where m.conversationId = :conversation and m.visibility in :visible and m.seq > :after
               and (m.dealQuoteId = :deal or m.dealOrderId = :deal)
             order by m.seq asc""")
    List<MessageJpaEntity> afterOfDeal(@Param("conversation") UUID conversationId,
                                       @Param("visible") Collection<Visibility> visible, @Param("after") long afterSeq,
                                       @Param("deal") UUID deal, Pageable page);

    /** {@link #before} of the design topic (chat by deal). */
    @Query("""
            select m from MessageJpaEntity m
             where m.conversationId = :conversation and m.visibility in :visible and m.seq < :before
               and m.designTopic = true
             order by m.seq desc""")
    List<MessageJpaEntity> beforeOfDesign(@Param("conversation") UUID conversationId,
                                          @Param("visible") Collection<Visibility> visible,
                                          @Param("before") long beforeSeq, Pageable page);

    @Query("""
            select m from MessageJpaEntity m
             where m.conversationId = :conversation and m.visibility in :visible and m.seq > :after
               and m.designTopic = true
             order by m.seq asc""")
    List<MessageJpaEntity> afterOfDesign(@Param("conversation") UUID conversationId,
                                         @Param("visible") Collection<Visibility> visible,
                                         @Param("after") long afterSeq, Pageable page);

    @Query("select m from MessageJpaEntity m where m.id in :ids and m.visibility in :visible")
    List<MessageJpaEntity> findAllVisible(@Param("ids") Collection<UUID> ids,
                                          @Param("visible") Collection<Visibility> visible);

    /**
     * What the customer wrote or attached in any of their own conversations (the same reach as
     * {@code ordering.check_delivery_batch_of_order}: a general or project conversation's order is only the one it was
     * opened about), not taken back, newest first.
     */
    @Query("""
            select m from MessageJpaEntity m, ConversationJpaEntity c
             where c.id = m.conversationId and c.customerId = :customer
               and m.senderType = :sender and m.kind in :kinds and m.deletedAt is null
             order by m.sentAt desc, m.seq desc""")
    List<MessageJpaEntity> sentByCustomer(@Param("customer") UUID customerId, @Param("sender") SenderType sender,
                                          @Param("kinds") Collection<MessageKind> kinds, Pageable page);
}
