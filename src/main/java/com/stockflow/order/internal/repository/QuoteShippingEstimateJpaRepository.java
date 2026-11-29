package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.QuoteShippingEstimateJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The Sales shipping estimates of quotes (HOP-DONG-API-2 SE). Each read is one statement over
 * {@code ix_quote_shipping_estimate_quote}; the id breaks a tie of two rows computed in the same instant (ids are
 * time-ordered).
 */
public interface QuoteShippingEstimateJpaRepository extends JpaRepository<QuoteShippingEstimateJpaEntity, UUID> {

    /** The quote's newest estimate of this kind. */
    Optional<QuoteShippingEstimateJpaEntity> findFirstByQuoteIdAndKindOrderByComputedAtDescIdDesc(UUID quoteId,
                                                                                                String kind);

    /** The newest estimate of this kind of one revision of the quote, made for exactly these lines. */
    Optional<QuoteShippingEstimateJpaEntity>
            findFirstByQuoteIdAndRevisionAndKindAndLinesFingerprintOrderByComputedAtDescIdDesc(
            UUID quoteId, int revision, String kind, String linesFingerprint);

    /** Every estimate of this kind of the quote, newest first. */
    List<QuoteShippingEstimateJpaEntity> findAllByQuoteIdAndKindOrderByComputedAtDescIdDesc(UUID quoteId,
                                                                                           String kind);

    /** The quote's current revision, without loading the quote; empty for no such quote. */
    @Query("select q.revision from QuoteJpaEntity q where q.id = :quoteId")
    Optional<Integer> revisionOf(@Param("quoteId") UUID quoteId);
}
