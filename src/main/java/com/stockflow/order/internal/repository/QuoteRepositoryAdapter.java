package com.stockflow.order.internal.repository;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.persistence.Specs;
import com.stockflow.order.internal.domain.PriceTier;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteLine;
import com.stockflow.order.internal.domain.QuoteLineRemoval;
import com.stockflow.order.internal.entity.QuoteLineRemovalJpaEntity;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.entity.QuoteJpaEntity;
import com.stockflow.order.internal.entity.QuoteFeeLineJpaEntity;
import com.stockflow.order.internal.entity.QuoteLineJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Repository
class QuoteRepositoryAdapter implements QuoteRepository, QuoteSearch {

    /** Wait at most this long for another writer of the same quote, then answer 409 rather than hang. */
    private static final Map<String, Object> LOCK_TIMEOUT = Map.of("jakarta.persistence.lock.timeout", 3000);

    private final QuoteJpaRepository jpa;
    private final EntityManager entityManager;

    QuoteRepositoryAdapter(QuoteJpaRepository jpa, EntityManager entityManager) {
        this.jpa = jpa;
        this.entityManager = entityManager;
    }

    @Override
    public Optional<Quote> findById(UUID id) {
        return jpa.findByIdWithLines(id).map(QuoteRepositoryAdapter::toDomain);
    }

    /**
     * Takes the row lock <i>before</i> loading, as {@code StockPackageRepositoryAdapter} does. Loading first and
     * locking with {@code refresh(PESSIMISTIC_WRITE)} fails under contention: the waiting caller holds the
     * version it read before the winner committed, and Hibernate's versioned lock refuses it with an
     * optimistic-lock error instead of letting it see the winner's result — two concurrent conversions
     * would answer one of them 409 rather than "already converted". The refresh after the lock only makes
     * sure a copy already in the persistence context is replaced by the committed row.
     */
    @Override
    public Optional<Quote> findByIdForUpdate(UUID id) {
        if (entityManager.createNativeQuery("SELECT id FROM ordering.quote WHERE id = :id FOR UPDATE")
                .setParameter("id", id).getResultList().isEmpty()) {
            return Optional.empty();
        }
        return jpa.findByIdWithLines(id).map(entity -> {
            entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE, LOCK_TIMEOUT);
            return toDomain(entity);
        });
    }

    @Override
    public List<Quote> findAllById(java.util.Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        // The lines are fetched with the quotes; their tiers and the fee lines load in batches (batch_size).
        return jpa.findAllByIdWithLines(ids).stream().map(QuoteRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Optional<Quote> findByRequestId(UUID requestId) {
        return jpa.findIdByRequestId(requestId).flatMap(this::findById);
    }

    @Override
    public void lockRequest(UUID requestId) {
        entityManager.createNativeQuery("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .setParameter("key", "quote-request:" + requestId)
                .getSingleResult();
    }

    @Override
    public Quote save(Quote quote) {
        QuoteJpaEntity entity = jpa.findByIdWithLines(quote.id()).orElseGet(() -> {
            QuoteJpaEntity created = new QuoteJpaEntity(quote.id(), quote.quoteNumber(), quote.requestId(),
                    quote.customerId(), quote.salesOwnerId());
            if (quote.supplement() != null) {
                created.supplement(quote.supplement().baseQuoteId(), quote.supplement().amendsOrderId(),
                        quote.supplement().number());
            }
            if (quote.requotedFrom() != null) {
                created.requotedFrom(quote.requotedFrom().quoteId(), quote.requotedFrom().orderId());
            }
            return created;
        });
        Quote.Offer offer = quote.offer();
        entity.apply(quote.status(), quote.revision(), offer.validUntil(), offer.terms(), quote.sentAt(), quote.sentBy(), quote.respondedAt(),
                quote.respondedBy(), quote.customerFeedback(), quote.cancellationReason(), quote.convertedOrderId(),
                quote.convertedAt(), offer.requestedDeliveryDate());
        entity.deliveryPlan(offer.plannedDeliveryBatches(), offer.deliveryProvinceCode(), offer.deliveryProvinceName());
        com.stockflow.order.internal.domain.QuoteDeliveryAddress address = offer.deliveryAddress();
        entity.deliveryAddress(address == null ? null : address.addressId(),
                address == null ? null : address.recipientName(), address == null ? null : address.phone(),
                address == null ? null : address.line1(), address == null ? null : address.line2(),
                address == null ? null : address.wardCode(), address == null ? null : address.wardName(),
                address == null ? null : address.countryCode(), address == null ? null : address.postalCode(),
                address == null ? null : address.geo(), offer.originWarehouseId());
        entity.priceReview(quote.priceReviewPending());
        entity.pricingRequest(quote.pricingRequestId());
        entity.projectAndRevision(quote.projectId(), quote.revisionCause(), quote.revisionNote());
        Map<UUID, QuoteLineJpaEntity> existing = entity.getLines().stream()
                .collect(Collectors.toMap(QuoteLineJpaEntity::getId, Function.identity()));
        // A revised draft may drop lines: they go (orphan removal), the others are written in place.
        boolean dropped = entity.getLines()
                .removeIf(row -> offer.lines().stream().noneMatch(line -> line.id().equals(row.getId())));
        if (dropped && !entity.isNew()) {
            // Hibernate flushes inserts before deletes: without this, a new line taking a dropped
            // line's number would hit uk_quote_line_no before the old row is gone.
            entityManager.flush();
        }
        for (QuoteLine line : offer.lines()) {
            QuoteLineJpaEntity row = existing.get(line.id());
            if (row == null) {
                row = new QuoteLineJpaEntity(line.id());
                entity.addLine(row);
            }
            List<QuoteLineJpaEntity.Tier> tiers = line.tiers().stream().map(QuoteRepositoryAdapter::tierRow).toList();
            java.math.BigDecimal price = line.acceptedUnitPrice() == null ? null : line.acceptedUnitPrice().amount();
            if (line.legacy()) {
                row.applyLegacy(line.lineNo(), line.sku().code(), line.designSnapshotId(), line.printSpec(),
                        line.quantity(), tiers, line.acceptedQuantity(), price);
            } else {
                row.applyCartons(line.lineNo(), line.sku().code(), line.uomConversionId(), line.unitsPerCarton(),
                        line.quantity(), tiers, line.acceptedQuantity(), price, line.taxClass(), line.taxRate());
                row.applyShipping(line.batchCartons(), line.shippingSurchargePerCarton());
                row.pricingRequestLine(line.pricingRequestLineId());
                row.applyCartonSurcharge(
                        com.stockflow.order.internal.domain.CartonSurcharge.perCartonOf(line.cartonSurcharge()),
                        com.stockflow.order.internal.domain.CartonSurcharge.reasonOf(line.cartonSurcharge()));
            }
            QuoteLine.Amendment amendment = line.amendment();
            row.applyAmendment(amendment == null ? null : amendment.role().name(),
                    amendment == null ? null : amendment.orderLineId(),
                    amendment == null ? null : amendment.cartonsBefore(),
                    amendment == null ? null : amendment.unitPriceBefore());
        }
        // 4B-3: the fee lines, written in place; a fee no longer on the draft goes (orphan removal).
        Map<UUID, QuoteFeeLineJpaEntity> existingFees = entity.getFees().stream()
                .collect(Collectors.toMap(QuoteFeeLineJpaEntity::getId, Function.identity()));
        boolean feesDropped = entity.getFees()
                .removeIf(row -> offer.fees().stream().noneMatch(fee -> fee.id().equals(row.getId())));
        boolean chargesCleared = offer.fees().stream().anyMatch(fee -> fee.plate() == null
                && existingFees.containsKey(fee.id()) && existingFees.get(fee.id()).getPlateSetId() != null);
        if ((feesDropped || chargesCleared) && !entity.isNew()) {
            // As for lines: a new plate fee of the same SKU would hit uk_quote_fee_line_plate before the old row goes.
            // B2.5: and a quote going back to its draft clears its plate charges, which tg_quote_fee_line_plate_frozen
            // lets only a DRAFT do - the quote row (its new status) is written first.
            entityManager.flush();
        }
        for (com.stockflow.order.internal.domain.QuoteFee fee : offer.fees()) {
            QuoteFeeLineJpaEntity row = existingFees.get(fee.id());
            if (row == null) {
                row = new QuoteFeeLineJpaEntity(fee.id());
                entity.addFee(row);
            }
            row.apply(fee.kind(), fee.sku() == null ? null : fee.sku().code(),
                    fee.amount() == null ? null : fee.amount().amount(), fee.taxClass(), fee.taxRate());
            com.stockflow.order.internal.domain.QuoteFee.PlateCharge plate = fee.plate();
            row.applyPlate(plate == null ? null : plate.setId(), plate == null ? null : plate.cause().name(),
                    plate == null ? null : plate.cost(),
                    plate == null ? null : plate.zone(fee.amount().amount()).name(),
                    plate == null ? List.of() : plate.makings().stream().map(m -> new QuoteFeeLineJpaEntity.Making(
                            m.setId(), m.cause().name(), m.cost())).toList());
            row.applyPrefilled(fee.prefilled());
        }
        // §6: the order lines a supplement removes, written whole: a removal no longer on the draft goes.
        java.util.Set<UUID> kept = quote.removals().stream().map(QuoteLineRemoval::id).collect(Collectors.toSet());
        boolean removalsDropped = entity.getRemovals().removeIf(row -> !kept.contains(row.getId()));
        if (removalsDropped && !entity.isNew()) {
            entityManager.flush();   // a removal of the same SKU again would hit uk_quote_line_removal first
        }
        java.util.Set<UUID> held = entity.getRemovals().stream().map(QuoteLineRemovalJpaEntity::getId)
                .collect(Collectors.toSet());
        quote.removals().stream().filter(removal -> !held.contains(removal.id())).forEach(removal ->
                entity.addRemoval(new QuoteLineRemovalJpaEntity(removal.id(), removal.orderLineId(),
                        removal.sku().code(), removal.cartonsBefore(), removal.unitPriceBefore(),
                        java.time.Instant.now())));
        return toDomain(jpa.saveAndFlush(entity));
    }

    @Override
    public void recordTransition(UUID quoteId, int revision, QuoteStatus from, QuoteStatus to, String reason,
                                 String offer, Instant at, UUID by) {
        entityManager.createNativeQuery("""
                        INSERT INTO ordering.quote_status_history
                               (id, quote_id, revision, from_status, to_status, reason, offer, changed_at, changed_by)
                        VALUES (:id, :quote, :revision, :from, :to, :reason, CAST(:offer AS jsonb), :at, :by)""")
                .setParameter("id", com.stockflow.common.id.Identifiers.newId())
                .setParameter("quote", quoteId)
                .setParameter("revision", revision)
                .setParameter("from", from == null ? null : from.name())
                .setParameter("to", to.name())
                .setParameter("reason", reason)
                .setParameter("offer", offer)
                .setParameter("at", Timestamp.from(at))
                .setParameter("by", by)
                .executeUpdate();
    }

    @Override
    public void touch(UUID quoteId, Instant at) {
        entityManager.createNativeQuery("""
                        UPDATE ordering.quote SET version = version + 1, last_modified_at = :at,
                               last_modified_by = 'system'
                         WHERE id = :quote""")
                .setParameter("at", Timestamp.from(at)).setParameter("quote", quoteId).executeUpdate();
    }

    @Override
    public List<UUID> sentAndExpiredBy(Instant now, int limit) {
        return jpa.findSentExpiredBy(now, PageRequest.of(0, limit));
    }

    /** Same counter table and upsert as TO-/ADJ-/GR-/SR- numbers; a rollback leaves a gap, never a duplicate. */
    @Override
    public String nextNumber(LocalDate day) {
        Number value = (Number) entityManager.createNativeQuery("""
                        INSERT INTO platform.document_sequence (document_type, sequence_date, last_value)
                        VALUES ('QT', :day, 1)
                        ON CONFLICT (document_type, sequence_date)
                        DO UPDATE SET last_value = platform.document_sequence.last_value + 1
                        RETURNING last_value""")
                .setParameter("day", day)
                .getSingleResult();
        return "QT-%s-%04d".formatted(day.format(DateTimeFormatter.BASIC_ISO_DATE), value.longValue());
    }

    @Override
    public Page<Row> search(Criteria criteria, Pageable pageable) {
        return jpa.findAll(spec(criteria), pageable).map(QuoteRepositoryAdapter::toRow);
    }

    /**
     * One statement grouped by the stored status, over the very {@link #spec} the list pages through, so a tab never
     * counts what its list does not show. The expiry and the revision being written are counted beside the status
     * rather than grouped by, as conditional counts: the service reads each status as the list reads its rows.
     */
    @Override
    public List<StatusCount> statusCounts(Criteria criteria) {
        org.hibernate.query.criteria.HibernateCriteriaBuilder cb =
                (org.hibernate.query.criteria.HibernateCriteriaBuilder) entityManager.getCriteriaBuilder();
        jakarta.persistence.criteria.CriteriaQuery<Object[]> query = cb.createQuery(Object[].class);
        jakarta.persistence.criteria.Root<QuoteJpaEntity> root = query.from(QuoteJpaEntity.class);
        jakarta.persistence.criteria.Predicate where = spec(criteria).toPredicate(root, query, cb);
        jakarta.persistence.criteria.Path<QuoteStatus> status = root.get("status");
        jakarta.persistence.criteria.Path<UUID> id = root.get("id");
        query.multiselect(status, cb.count(id),
                        cb.count(cb.<UUID>selectCase().when(cb.and(cb.equal(status, QuoteStatus.SENT),
                                cb.lessThanOrEqualTo(root.<Instant>get("validUntil"), criteria.now())), id)),
                        cb.count(cb.<UUID>selectCase().when(cb.isNotNull(root.get("sentAt")), id)),
                        cb.count(cb.<UUID>selectCase().when(cb.equal(root.get("priceReview"), "PENDING"), id)))
                .groupBy(status);
        if (where != null) {
            query.where(where);
        }
        return entityManager.createQuery(query).getResultList().stream()
                .map(r -> new StatusCount((QuoteStatus) r[0], ((Number) r[1]).longValue(), ((Number) r[2]).longValue(),
                        ((Number) r[3]).longValue(), ((Number) r[4]).longValue()))
                .toList();
    }

    /** What the list searches: {@link Criteria} as a specification, shared by the page and the counts. */
    private static Specification<QuoteJpaEntity> spec(Criteria criteria) {
        return Specification
                .<QuoteJpaEntity>allOf(Specs.eq("customerId", criteria.customerId()))
                // Specs.in: null is any customer (never empty: Criteria refuses it).
                .and(Specs.in("customerId", criteria.customerIds()))
                .and(criteria.validUntilBefore() == null ? null : (root, query, cb) ->
                        cb.lessThan(root.<Instant>get("validUntil"), criteria.validUntilBefore()))
                .and(Specs.contains("quoteNumber", criteria.number()))
                // Specs.eq: null is any project - an optional filter, never a scope.
                .and(Specs.eq("projectId", criteria.projectId()))
                .and(criteria.legacyOnly() ? (root, query, cb) -> cb.isNull(root.get("projectId")) : null)
                .and(criteria.statuses() == null || criteria.statuses().isEmpty()
                        ? null : statusAt(criteria.statuses(), criteria.now()))
                .and(criteria.seenByCustomerOnly()
                        ? Specification.<QuoteJpaEntity>anyOf(Specs.in("status", java.util.Arrays.stream(QuoteStatus.values())
                                        .filter(QuoteStatus::seenByCustomer).toList()),
                                // Cancelled after it was sent, or a revision being written after it was sent
                                // (Quote#seenByCustomer).
                                (root, query, cb) -> cb.and(root.get("status").in(QuoteStatus.CANCELLED,
                                        QuoteStatus.DRAFT), cb.isNotNull(root.get("sentAt"))))
                        : null)
                // 14 BR-10: the Sales Manager's queue - drafts waiting for their prices to be approved.
                .and(criteria.priceReviewPendingOnly()
                        ? (root, query, cb) -> cb.equal(root.get("priceReview"), "PENDING") : null);
    }

    /**
     * The statuses as read at {@code now} ({@code Quote.statusAt}): a SENT quote past its validity is EXPIRED - found
     * under EXPIRED and not under SENT - from the moment it passes, not only once {@code QuoteExpirySweeper} has written
     * it down, up to five minutes later. Every other status is the stored one.
     */
    private static Specification<QuoteJpaEntity> statusAt(List<QuoteStatus> wanted, Instant now) {
        return (root, query, cb) -> {
            List<jakarta.persistence.criteria.Predicate> any = new java.util.ArrayList<>();
            List<QuoteStatus> stored = wanted.stream()
                    .filter(status -> status != QuoteStatus.SENT && status != QuoteStatus.EXPIRED).toList();
            if (!stored.isEmpty()) {
                any.add(root.get("status").in(stored));
            }
            if (wanted.contains(QuoteStatus.SENT)) {
                any.add(cb.and(cb.equal(root.get("status"), QuoteStatus.SENT),
                        cb.greaterThan(root.<Instant>get("validUntil"), now)));
            }
            if (wanted.contains(QuoteStatus.EXPIRED)) {
                any.add(cb.equal(root.get("status"), QuoteStatus.EXPIRED));
                any.add(cb.and(cb.equal(root.get("status"), QuoteStatus.SENT),
                        cb.lessThanOrEqualTo(root.<Instant>get("validUntil"), now)));
            }
            return cb.or(any.toArray(jakarta.persistence.criteria.Predicate[]::new));
        };
    }

    @Override
    public List<Transition> history(UUID quoteId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT revision, from_status, to_status, reason, CAST(offer AS text), changed_at, changed_by
                          FROM ordering.quote_status_history WHERE quote_id = :quote ORDER BY changed_at, id""")
                .setParameter("quote", quoteId)
                .getResultList();
        return rows.stream().map(QuoteRepositoryAdapter::toTransition).toList();
    }

    @Override
    public Map<UUID, List<Transition>> histories(java.util.Collection<UUID> quoteIds) {
        if (quoteIds == null || quoteIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT revision, from_status, to_status, reason, CAST(offer AS text), changed_at, changed_by,
                               quote_id
                          FROM ordering.quote_status_history WHERE quote_id IN (:quotes)
                         ORDER BY quote_id, changed_at, id""")
                .setParameter("quotes", List.copyOf(quoteIds))
                .getResultList();
        Map<UUID, List<Transition>> histories = new java.util.LinkedHashMap<>();
        rows.forEach(r -> histories.computeIfAbsent((UUID) r[7], id -> new java.util.ArrayList<>()).add(toTransition(r)));
        return histories;
    }

    private static Transition toTransition(Object[] r) {
        return new Transition(((Number) r[0]).intValue(),
                r[1] == null ? null : QuoteStatus.valueOf((String) r[1]), QuoteStatus.valueOf((String) r[2]),
                (String) r[3], (String) r[4], toInstant(r[5]), (UUID) r[6]);
    }

    @Override
    public Optional<Row> findRow(UUID quoteId) {
        return jpa.findById(quoteId).map(QuoteRepositoryAdapter::toRow);
    }

    @Override
    public Map<UUID, Instant> lastSentValidUntil(java.util.Collection<UUID> quoteIds) {
        if (quoteIds == null || quoteIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT DISTINCT ON (quote_id) quote_id, offer ->> 'validUntil'
                          FROM ordering.quote_status_history
                         WHERE quote_id IN (:quotes) AND to_status = 'SENT' AND offer IS NOT NULL
                         ORDER BY quote_id, changed_at DESC, id DESC""")
                .setParameter("quotes", List.copyOf(quoteIds))
                .getResultList();
        Map<UUID, Instant> validity = new java.util.HashMap<>();
        rows.stream().filter(r -> r[1] != null).forEach(r -> validity.put((UUID) r[0], Instant.parse((String) r[1])));
        return validity;
    }

    @Override
    public Map<UUID, ConvertedOrderRef> convertedOrders(java.util.Collection<UUID> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT id, order_number, status FROM ordering.customer_order WHERE id IN (:orders)""")
                .setParameter("orders", List.copyOf(new java.util.HashSet<>(orderIds)))
                .getResultList();
        Map<UUID, ConvertedOrderRef> orders = new java.util.HashMap<>();
        rows.forEach(r -> orders.put((UUID) r[0], new ConvertedOrderRef((UUID) r[0], (String) r[1], (String) r[2])));
        return orders;
    }

    @Override
    public Optional<UUID> liveSupplementOf(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        SELECT id FROM ordering.quote
                         WHERE amends_order_id = :order AND kind = 'SUPPLEMENT'
                           AND status IN ('DRAFT', 'SENT', 'CHANGES_REQUESTED', 'ACCEPTED')""")
                .setParameter("order", orderId)
                .getResultList();
        return ids.stream().findFirst();
    }

    @Override
    public int nextSupplementNumber(UUID baseQuoteId) {
        Number last = (Number) entityManager.createNativeQuery("""
                        SELECT COALESCE(max(supplement_no), 0) FROM ordering.quote
                         WHERE base_quote_id = :base AND kind = 'SUPPLEMENT'""")
                .setParameter("base", baseQuoteId)
                .getSingleResult();
        return last.intValue() + 1;
    }

    @Override
    public Optional<UUID> quoteConvertedInto(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        SELECT id FROM ordering.quote WHERE converted_order_id = :order AND kind = 'STANDARD'
                         ORDER BY converted_at DESC NULLS LAST LIMIT 1""")
                .setParameter("order", orderId)
                .getResultList();
        return ids.stream().findFirst();
    }

    @Override
    public Optional<QuoteOfOrder> quoteOfOrder(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT q.id, q.quote_number, q.origin_warehouse_id, q.sales_owner_id,
                               (SELECT h.changed_by FROM ordering.quote_status_history h
                                 WHERE h.quote_id = q.id AND h.from_status IS NULL AND h.to_status = 'DRAFT'
                                 ORDER BY h.changed_at LIMIT 1),
                               q.sent_by
                          FROM ordering.quote q
                         WHERE q.converted_order_id = :order AND q.kind = 'STANDARD'
                         ORDER BY q.converted_at DESC NULLS LAST LIMIT 1""")
                .setParameter("order", orderId)
                .getResultList();
        return rows.stream().findFirst().map(r -> new QuoteOfOrder((UUID) r[0], (String) r[1], (UUID) r[2],
                (UUID) r[3], (UUID) r[4], (UUID) r[5]));
    }

    @Override
    public Optional<Integer> plannedDeliveryBatchesOf(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Number> planned = entityManager.createNativeQuery("""
                        SELECT planned_delivery_batches FROM ordering.quote
                         WHERE converted_order_id = :order AND kind = 'STANDARD' AND planned_delivery_batches IS NOT NULL
                         ORDER BY converted_at DESC NULLS LAST LIMIT 1""")
                .setParameter("order", orderId)
                .getResultList();
        return planned.stream().findFirst().map(Number::intValue);
    }

    @Override
    public List<java.time.LocalDate> suggestedDeliveryDatesOf(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<Object> dates = entityManager.createNativeQuery("""
                        SELECT d FROM (SELECT suggested_delivery_dates FROM ordering.quote
                                        WHERE converted_order_id = :order AND kind = 'STANDARD'
                                        ORDER BY converted_at DESC NULLS LAST LIMIT 1) q,
                                      unnest(q.suggested_delivery_dates) d
                         ORDER BY d""")
                .setParameter("order", orderId)
                .getResultList();
        return dates.stream().map(QuoteRepositoryAdapter::localDate).toList();
    }

    @Override
    public void suggestDeliveryDates(UUID quoteId, java.util.Collection<java.time.LocalDate> dates) {
        if (quoteId == null || dates == null || dates.isEmpty()) {
            return;
        }
        // A date array as text ('{2026-12-10,2026-12-20}'): a JDBC array parameter is not portable through JPA.
        String given = dates.stream().filter(java.util.Objects::nonNull).distinct().sorted()
                .map(java.time.LocalDate::toString).collect(java.util.stream.Collectors.joining(",", "{", "}"));
        entityManager.flush();
        entityManager.createNativeQuery("""
                        UPDATE ordering.quote
                           SET suggested_delivery_dates = (
                                 SELECT COALESCE(array_agg(d ORDER BY d), '{}'::date[])
                                   FROM (SELECT DISTINCT d
                                           FROM unnest(suggested_delivery_dates || CAST(:dates AS date[])) d
                                          ORDER BY d LIMIT :most) earliest)
                         WHERE id = :id""")
                .setParameter("dates", given)
                .setParameter("most", MAX_SUGGESTED_DELIVERY_DATES)
                .setParameter("id", quoteId)
                .executeUpdate();
    }

    private static java.time.LocalDate localDate(Object value) {
        return value instanceof java.sql.Date date ? date.toLocalDate() : (java.time.LocalDate) value;
    }

    @Override
    public List<ByRequest> byRequestIds(java.util.Collection<UUID> requestIds) {
        if (requestIds == null || requestIds.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT request_id, id, quote_number, sent_at, status::text FROM ordering.quote
                         WHERE request_id IN (:requests)""")
                .setParameter("requests", List.copyOf(requestIds))
                .getResultList();
        // sent_at is cleared by nothing: a quote reopened for a revision keeps it (Quote#revisingSentQuote).
        return rows.stream().map(r -> new ByRequest((UUID) r[0], (UUID) r[1], (String) r[2],
                r[3] == null ? null : toInstant(r[3]), (String) r[4])).toList();
    }

    @Override
    public List<ByRequest> byIds(java.util.Collection<UUID> quoteIds) {
        if (quoteIds == null || quoteIds.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT request_id, id, quote_number, sent_at, status::text FROM ordering.quote
                         WHERE id IN (:quotes)""")
                .setParameter("quotes", List.copyOf(quoteIds))
                .getResultList();
        return rows.stream().map(r -> new ByRequest((UUID) r[0], (UUID) r[1], (String) r[2],
                r[3] == null ? null : toInstant(r[3]), (String) r[4])).toList();
    }

    @Override
    public List<DealLineRow> projectDealLines(java.util.Collection<UUID> projectIds) {
        if (projectIds == null || projectIds.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT q.project_id, q.id, q.quote_number, q.version, q.status::text, q.sent_at, q.valid_until,
                               q.delivery_address_id,
                               NULLIF(concat_ws(', ', q.delivery_line1, q.delivery_ward_name,
                                                q.delivery_province_name), ''),
                               o.id, o.order_number, c.status::text, l.sku, COALESCE(l.accepted_cartons, l.cartons),
                               o.status::text, s.id, CASE WHEN s.sent_at IS NOT NULL THEN s.quote_number END
                          FROM ordering.quote q
                          LEFT JOIN ordering.customer_order o ON o.id = q.converted_order_id
                          LEFT JOIN ordering.sales_contract c ON c.order_id = o.id AND c.status <> 'CANCELLED'
                          LEFT JOIN ordering.quote s ON s.amends_order_id = o.id AND s.kind = 'SUPPLEMENT'
                                AND s.status IN ('DRAFT', 'SENT', 'CHANGES_REQUESTED', 'ACCEPTED')
                          LEFT JOIN ordering.quote_line l ON l.quote_id = q.id AND l.sku IS NOT NULL
                         WHERE q.project_id IN (:projects) AND q.kind = 'STANDARD'
                           AND (q.status IN ('DRAFT', 'SENT', 'CHANGES_REQUESTED', 'ACCEPTED')
                                OR (q.status = 'CONVERTED' AND o.status <> 'CANCELLED'
                                    AND (c.status IS NULL
                                         OR c.status IN ('DRAFT', 'SENT', 'CUSTOMER_SIGNED', 'SIGNED'))))
                         ORDER BY q.quote_number, l.line_no""")
                .setParameter("projects", List.copyOf(new java.util.HashSet<>(projectIds)))
                .getResultList();
        return rows.stream().map(r -> new DealLineRow((UUID) r[0], (UUID) r[1], (String) r[2],
                ((Number) r[3]).longValue(), QuoteStatus.valueOf((String) r[4]), r[5] == null ? null : toInstant(r[5]),
                toInstant(r[6]), (UUID) r[7], (String) r[8], (UUID) r[9], (String) r[10], (String) r[11],
                (String) r[12], r[13] == null ? null : ((Number) r[13]).intValue(), (String) r[14], (UUID) r[15],
                (String) r[16])).toList();
    }

    @Override
    public Optional<UUID> baseOfSupplement(UUID quoteId) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        SELECT base_quote_id FROM ordering.quote WHERE id = :quote AND kind = 'SUPPLEMENT'""")
                .setParameter("quote", quoteId).getResultList();
        return ids.stream().filter(java.util.Objects::nonNull).findFirst();
    }

    @Override
    public java.util.Optional<OrderOfQuote> orderOfQuote(UUID quoteId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT o.id, o.order_number, o.status::text, c.id, c.status::text
                          FROM ordering.quote q
                          JOIN ordering.customer_order o ON o.id = q.converted_order_id
                          LEFT JOIN ordering.sales_contract c ON c.order_id = o.id AND c.status <> 'CANCELLED'
                         WHERE q.id = :quote""")
                .setParameter("quote", quoteId).getResultList();
        return rows.stream().findFirst().map(r -> new OrderOfQuote((UUID) r[0], (String) r[1], (String) r[2],
                (UUID) r[3], (String) r[4]));
    }

    private static Instant toInstant(Object value) {
        return switch (value) {
            case Instant instant -> instant;
            case Timestamp timestamp -> timestamp.toInstant();
            case java.time.OffsetDateTime offset -> offset.toInstant();
            default -> throw new IllegalStateException("Unexpected timestamp type " + value.getClass());
        };
    }

    private static Row toRow(QuoteJpaEntity e) {
        return new Row(e.getId(), e.getQuoteNumber(), e.getCustomerId(), e.getStatus(), e.getRevision(),
                e.getValidUntil(), e.getSentAt(), e.getConvertedOrderId(), e.getCreatedAt(),
                e.getCreatedBy(), e.getVersion(), e.isPriceReviewPending(), e.getProjectId(), e.getKind(),
                e.getBaseQuoteId());
    }

    static Quote toDomain(QuoteJpaEntity e) {
        List<QuoteLine> lines = e.getLines().stream().map(l -> withAmendment(toDomain(l), l)).toList();
        List<com.stockflow.order.internal.domain.QuoteFee> fees = e.getFees().stream()
                .sorted(java.util.Comparator.comparing(QuoteFeeLineJpaEntity::getKind)
                        .thenComparing(f -> f.getSku() == null ? "" : f.getSku()))
                .map(f -> new com.stockflow.order.internal.domain.QuoteFee(f.getId(), f.getKind(),
                        f.getSku() == null ? null : new Sku(f.getSku()),
                        f.getAmount() == null ? null : vnd(f.getAmount()), f.getTaxClass(), f.getTaxRate(),
                        f.getPlateSetId() == null ? null : new com.stockflow.order.internal.domain.QuoteFee.PlateCharge(
                                f.getPlateSetId(), com.stockflow.order.internal.domain.PlateSetCause.valueOf(
                                        f.getPlateCause()), f.getPlateCost(), f.getMakings().stream()
                                .map(m -> new com.stockflow.order.internal.domain.QuoteFee.PlateCharge.Making(
                                        m.getPlateSetId(), com.stockflow.order.internal.domain.PlateSetCause.valueOf(
                                                m.getPlateCause()), m.getPlateCost())).toList()),
                        f.isAmountPrefilled()))
                .toList();
        Quote quote = Quote.restore(e.getId(), e.getQuoteNumber(), e.getRequestId(), e.getCustomerId(), e.getStatus(),
                e.getRevision(), new Quote.Offer(e.getValidUntil(), e.getTerms(), e.getRequestedDeliveryDate(), lines, fees,
                        e.getPlannedDeliveryBatches(), e.getDeliveryProvinceCode(), e.getDeliveryProvinceName(),
                        deliveryAddress(e), e.getOriginWarehouseId()),
                e.getSentAt(), e.getSentBy(), e.getRespondedAt(), e.getRespondedBy(), e.getCustomerFeedback(),
                e.getCancellationReason(), e.getConvertedOrderId(), e.getConvertedAt(), e.isPriceReviewPending(),
                e.getSalesOwnerId(), e.getProjectId(), e.isLegacyNoProject(), e.getRevisionCause(),
                e.getRevisionNote());
        quote.restorePricingRequest(e.getPricingRequestId());
        if (e.getRequotedFromQuoteId() != null || e.getRequotedFromOrderId() != null) {
            quote.requotedFrom(new Quote.RequotedFrom(e.getRequotedFromQuoteId(), e.getRequotedFromOrderId()));
        }
        if (!"SUPPLEMENT".equals(e.getKind())) {
            return quote;
        }
        return quote.restoreSupplement(new Quote.Supplement(e.getBaseQuoteId(), e.getAmendsOrderId(),
                e.getSupplementNo()), e.getRemovals().stream()
                .sorted(java.util.Comparator.comparing(QuoteLineRemovalJpaEntity::getSku))
                .map(r -> new QuoteLineRemoval(r.getId(), r.getOrderLineId(), new Sku(r.getSku()),
                        r.getCartonsBefore(), r.getUnitPriceBefore())).toList());
    }

    /** The snapshot of the delivery address (VC-7); null when the quote has none. */
    private static com.stockflow.order.internal.domain.QuoteDeliveryAddress deliveryAddress(QuoteJpaEntity e) {
        return e.getDeliveryLine1() == null ? null : new com.stockflow.order.internal.domain.QuoteDeliveryAddress(
                e.getDeliveryAddressId(), e.getDeliveryRecipientName(), e.getDeliveryPhone(), e.getDeliveryLine1(),
                e.getDeliveryLine2(), e.getDeliveryWardCode(), e.getDeliveryWardName(), e.getDeliveryProvinceCode(),
                e.getDeliveryProvinceName(), e.getDeliveryCountryCode(), e.getDeliveryPostalCode(), e.getDeliveryGeo());
    }

    private static QuoteLine toDomain(QuoteLineJpaEntity l) {
        List<PriceTier> tiers = l.getTiers().stream().map(QuoteRepositoryAdapter::tier).toList();
        Money price = l.getAcceptedUnitPrice() == null ? null : vnd(l.getAcceptedUnitPrice());
        return l.getSku() == null
                ? QuoteLine.legacy(l.getId(), l.getLineNo(), new Sku(l.getBlankSku()), l.getDesignSnapshotId(),
                        l.getPrintSpec(), l.getQuantity(), tiers, l.getAcceptedQuantity(), price)
                : QuoteLine.carton(l.getId(), l.getLineNo(), new Sku(l.getSku()), l.getUomConversionId(),
                        l.getUnitsPerCarton(), l.getCartons(), tiers, l.getAcceptedCartons(), price, l.getTaxClass(),
                        l.getTaxRate(), l.getBatchCartons(), l.getShippingSurchargePerCarton())
                        .withCartonSurcharge(l.getCartonSurchargePerCarton() == null ? null
                                : new com.stockflow.order.internal.domain.CartonSurcharge(
                                        l.getCartonSurchargePerCarton(), l.getCartonSurchargeReason()))
                        .fromPricingRequestLine(l.getPricingRequestLineId());
    }

    private static QuoteLine withAmendment(QuoteLine line, QuoteLineJpaEntity l) {
        return l.getLineRole() == null ? line : line.amending(new QuoteLine.Amendment(
                QuoteLine.LineRole.valueOf(l.getLineRole()), l.getAmendsOrderLineId(), l.getCartonsBefore(),
                l.getUnitPriceBefore() == null ? null : l.getUnitPriceBefore().stripTrailingZeros()
                        .setScale(0, java.math.RoundingMode.UNNECESSARY)));
    }

    /** Whole dong, as stored with four decimal places: compare and display without trailing zeros. */
    private static Money vnd(java.math.BigDecimal amount) {
        return new Money(amount.stripTrailingZeros().setScale(0, java.math.RoundingMode.UNNECESSARY), Money.VND);
    }

    /** A break and its band (B2.3) as {@code quote_price_tier} keeps them. */
    static QuoteLineJpaEntity.Tier tierRow(PriceTier tier) {
        com.stockflow.order.internal.domain.BandSnapshot band = tier.band();
        if (band == null) {
            return new QuoteLineJpaEntity.Tier(tier.minQuantity(), tier.unitPrice().amount());
        }
        return new QuoteLineJpaEntity.Tier(tier.minQuantity(), tier.unitPrice().amount(), band.costSheetId(),
                band.costBreakCartons(), band.unitCost(), band.pair().minPercent(), band.pair().targetPercent(),
                band.floorUnitPrice(), band.suggestedUnitPrice(), band.priceStep(), band.layer().name(),
                band.printProductTypeId(), band.zone().name(), band.takenAt());
    }

    static PriceTier tier(QuoteLineJpaEntity.Tier row) {
        PriceTier tier = new PriceTier(row.getMinQuantity(), vnd(row.getUnitPrice()));
        if (row.getBandSnapshotAt() == null) {
            return tier;
        }
        return tier.withBand(new com.stockflow.order.internal.domain.BandSnapshot(row.getCostSheetId(),
                row.getCostBreakCartons(), row.getUnitCost(),
                new com.stockflow.order.internal.domain.MarginPair(row.getMinMarkupPercent(),
                        row.getTargetMarkupPercent()), row.getFloorUnitPrice(), row.getSuggestedUnitPrice(),
                row.getSuggestedPriceStep(),
                com.stockflow.order.internal.domain.BandSnapshot.Layer.valueOf(row.getBandLayer()),
                row.getPrintProductTypeId(), com.stockflow.order.internal.domain.PriceZone.valueOf(row.getPriceZone()),
                row.getBandSnapshotAt()));
    }
}
