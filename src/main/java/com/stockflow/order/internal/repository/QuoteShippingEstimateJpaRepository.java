package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.QuoteShippingEstimateJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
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

    /**
     * The quote's newest estimate of this kind made for exactly these lines and planned batches, whatever its revision:
     * the fingerprint alone says the figures are of these cartons.
     */
    Optional<QuoteShippingEstimateJpaEntity> findFirstByQuoteIdAndKindAndLinesFingerprintOrderByComputedAtDescIdDesc(
            UUID quoteId, String kind, String linesFingerprint);

    /** The quote's newest estimate of this kind and method (VEHICLES, DISTANCE, or BUDGET before 2026-12-05). */
    Optional<QuoteShippingEstimateJpaEntity> findFirstByQuoteIdAndKindAndMethodOrderByComputedAtDescIdDesc(UUID quoteId,
                                                                                                         String kind,
                                                                                                         String method);

    /**
     * The quote's newest estimate of this kind and method made for exactly this offer, whatever its revision: the v3
     * fingerprint names the warehouse, the address, the batches and every line's cartons per batch (HOP-DONG-API §1.8),
     * over {@code ix_quote_shipping_estimate_fingerprint}.
     */
    Optional<QuoteShippingEstimateJpaEntity> findFirstByQuoteIdAndKindAndMethodAndLinesFingerprintOrderByComputedAtDescIdDesc(
            UUID quoteId, String kind, String method, String linesFingerprint);

    /**
     * As above, of any of these methods: the send matches a DISTANCE row, or a BUDGET row estimated before 2026-12-05
     * for exactly the offer (a quote waiting for its price approval then, or withdrawn and sent again unchanged).
     */
    Optional<QuoteShippingEstimateJpaEntity> findFirstByQuoteIdAndKindAndMethodInAndLinesFingerprintOrderByComputedAtDescIdDesc(
            UUID quoteId, String kind, Collection<String> methods, String linesFingerprint);

    /** The quote's newest estimate of this kind of any of these methods. */
    Optional<QuoteShippingEstimateJpaEntity> findFirstByQuoteIdAndKindAndMethodInOrderByComputedAtDescIdDesc(
            UUID quoteId, String kind, Collection<String> methods);

    /** Every estimate of this kind of the quote, newest first. */
    List<QuoteShippingEstimateJpaEntity> findAllByQuoteIdAndKindOrderByComputedAtDescIdDesc(UUID quoteId,
                                                                                           String kind);

    /** What an estimate needs of its quote: the current revision, and the customer whose Sales may act on it. */
    interface QuoteHead {
        int getRevision();

        UUID getCustomerId();

        /** What the carrier is told an estimate is for (HOP-DONG-API §1.3). */
        String getQuoteNumber();
    }

    /** The quote's current revision, customer and number, without loading the quote; empty for no such quote. */
    @Query("select q.revision as revision, q.customerId as customerId, q.quoteNumber as quoteNumber "
            + "from QuoteJpaEntity q where q.id = :quoteId")
    Optional<QuoteHead> headOf(@Param("quoteId") UUID quoteId);

    /** The delivery address snapshot a quote holds (VC-7), column by column. */
    interface QuoteDelivery {
        UUID getAddressId();

        String getRecipientName();

        String getPhone();

        String getLine1();

        String getLine2();

        String getWardCode();

        String getWardName();

        String getProvinceCode();

        String getProvinceName();

        String getCountryCode();

        String getPostalCode();

        java.math.BigDecimal getLatitude();

        java.math.BigDecimal getLongitude();

        String getGeoSource();
    }

    /**
     * The quote's delivery address snapshot, without loading the quote; empty for no such quote or a quote without one.
     * The budget of a saved quote is priced from it, not from the address book (HOP-DONG-API §1.8, review fix
     * 2026-12-01), so the estimate and the send read one address.
     */
    @Query("select q.deliveryAddressId as addressId, q.deliveryRecipientName as recipientName, q.deliveryPhone as phone, "
            + "q.deliveryLine1 as line1, q.deliveryLine2 as line2, q.deliveryWardCode as wardCode, "
            + "q.deliveryWardName as wardName, q.deliveryProvinceCode as provinceCode, "
            + "q.deliveryProvinceName as provinceName, q.deliveryCountryCode as countryCode, "
            + "q.deliveryPostalCode as postalCode, q.deliveryLatitude as latitude, q.deliveryLongitude as longitude, "
            + "q.deliveryGeoSource as geoSource from QuoteJpaEntity q where q.id = :quoteId and q.deliveryLine1 is not null")
    Optional<QuoteDelivery> deliveryOf(@Param("quoteId") UUID quoteId);
}
