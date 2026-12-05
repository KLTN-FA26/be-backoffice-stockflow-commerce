package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.ReprintReason;
import com.stockflow.order.internal.domain.SampleRound;
import com.stockflow.order.internal.domain.SampleRoundRepository;
import com.stockflow.order.internal.domain.SampleRounds;
import jakarta.persistence.EntityManager;
import org.hibernate.query.NativeQuery;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@link SampleRoundRepository} over {@code ordering.production_order_sample_round} and
 * {@code production_order_sample_media}, by native SQL through the entity manager - so the statements flush and run in
 * the caller's persistence context, in the order the caller makes them: a round is written before the production order
 * it moves, which {@code tg_production_order_sample} reads (round 1 before SAMPLE_PENDING, the approval before
 * IN_PRODUCTION). Plain rows with no life of their own beside {@link SampleRounds}, like a production order's lines.
 */
@Repository
class SampleRoundRepositoryAdapter implements SampleRoundRepository {

    private final EntityManager entityManager;

    SampleRoundRepositoryAdapter(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public SampleRounds of(UUID productionOrderId) {
        return of(Set.of(productionOrderId)).getOrDefault(productionOrderId,
                new SampleRounds(productionOrderId, List.of()));
    }

    @Override
    public Map<UUID, SampleRounds> of(Collection<UUID> productionOrderIds) {
        if (productionOrderIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT id, production_order_id, round_no, reprint_reason, opened_by, opened_at,
                               physical_sample_sent_on, result, customer_note, answered_by, answered_at
                          FROM ordering.production_order_sample_round
                         WHERE production_order_id IN (:ids) ORDER BY production_order_id, round_no""")
                .setParameter("ids", productionOrderIds)
                .getResultList();
        List<UUID> roundIds = rows.stream().map(row -> (UUID) row[0]).toList();
        Map<UUID, List<SampleRound.Media>> media = mediaOf(roundIds);
        Map<UUID, List<SampleRound.Line>> lines = linesOf(roundIds);
        Map<UUID, List<SampleRound>> rounds = new LinkedHashMap<>();
        for (Object[] row : rows) {
            UUID id = (UUID) row[0];
            rounds.computeIfAbsent((UUID) row[1], key -> new ArrayList<>()).add(new SampleRound(id, (UUID) row[1],
                    ((Number) row[2]).intValue(), row[3] == null ? null : ReprintReason.valueOf((String) row[3]),
                    (UUID) row[4], instant(row[5]), date(row[6]),
                    row[7] == null ? null : SampleRound.Result.valueOf((String) row[7]), (String) row[8],
                    (UUID) row[9], instant(row[10]), lines.getOrDefault(id, List.of()),
                    media.getOrDefault(id, List.of())));
        }
        Map<UUID, SampleRounds> result = new LinkedHashMap<>();
        rounds.forEach((order, list) -> result.put(order, new SampleRounds(order, list)));
        return result;
    }

    @Override
    public Optional<UUID> productionOrderOf(UUID roundId) {
        @SuppressWarnings("unchecked")
        List<UUID> found = entityManager.createNativeQuery("""
                        SELECT production_order_id FROM ordering.production_order_sample_round WHERE id = :id""")
                .setParameter("id", roundId)
                .getResultList();
        return found.stream().findFirst();
    }

    @Override
    public List<UUID> awaitingCustomer(UUID customerId) {
        @SuppressWarnings("unchecked")
        List<UUID> found = entityManager.createNativeQuery("""
                        SELECT p.id FROM ordering.production_order p
                          JOIN ordering.production_order_sample_round r ON r.production_order_id = p.id
                                                                       AND r.result IS NULL
                         WHERE p.customer_id = :customer AND p.status = 'SAMPLE_PENDING'
                         ORDER BY r.opened_at, p.id""")
                .setParameter("customer", customerId)
                .getResultList();
        return found;
    }

    @Override
    public IdPage ofCustomer(UUID customerId, int page, int size) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery("""
                        SELECT p.id FROM ordering.production_order p
                          JOIN ordering.production_order_sample_round r ON r.production_order_id = p.id
                         WHERE p.customer_id = :customer
                         GROUP BY p.id
                         ORDER BY bool_or(r.result IS NULL AND p.status = 'SAMPLE_PENDING') DESC, max(r.opened_at) DESC,
                                  p.id
                         LIMIT :size OFFSET :offset""")
                .setParameter("customer", customerId)
                .setParameter("size", size)
                .setParameter("offset", (long) page * size)
                .getResultList();
        long total = ((Number) entityManager.createNativeQuery("""
                        SELECT count(DISTINCT r.production_order_id) FROM ordering.production_order_sample_round r
                          JOIN ordering.production_order p ON p.id = r.production_order_id
                         WHERE p.customer_id = :customer""")
                .setParameter("customer", customerId)
                .getSingleResult()).longValue();
        return new IdPage(ids, total);
    }

    /**
     * When a queue row last moved (SORT-COL-0303): its production order's stamp, or the latest thing done in its sample
     * rounds - a round opened, answered or given photos, none of which writes the production order's own row (only
     * round 1 does). {@code GREATEST} skips the nulls.
     */
    private static final String LAST_TOUCHED =
            "GREATEST(COALESCE(p.last_modified_at, p.created_at), l.opened_at, l.answered_at, l.media_at)";

    @Override
    public IdPage queue(String state, UUID producerId, UUID customerId, Collection<UUID> warehouseIds, int page,
                        int size) {
        StringBuilder where = new StringBuilder("""
                 WHERE p.sample_approval_required
                   AND ((p.status = 'ACCEPTED' AND l.production_order_id IS NULL)
                        OR (p.status = 'SAMPLE_PENDING' AND (l.result IS NULL OR l.result = 'REPRINT_REQUESTED')))""");
        if (state != null) {
            where.append(switch (state) {
                case "NEEDS_ROUND" -> " AND l.production_order_id IS NULL";
                case "AWAITING_CUSTOMER" -> " AND l.production_order_id IS NOT NULL AND l.result IS NULL"
                        + " AND NOT l.needs_media";
                case "NEEDS_MEDIA" -> " AND l.production_order_id IS NOT NULL AND l.result IS NULL AND l.needs_media";
                case "REPRINT_REQUESTED" -> " AND l.result = 'REPRINT_REQUESTED'";
                default -> throw new IllegalArgumentException("No such queue state " + state);
            });
        }
        if (producerId != null) {
            where.append(" AND p.producer_id = :producer");
        }
        if (customerId != null) {
            where.append(" AND p.customer_id = :customer");
        }
        if (warehouseIds != null) {
            where.append(warehouseIds.isEmpty() ? " AND false" : " AND p.receiving_warehouse_id IN (:warehouses)");
        }
        String from = """
                  FROM ordering.production_order p
                  LEFT JOIN (SELECT DISTINCT ON (r.production_order_id) r.production_order_id, r.result,
                                    r.opened_at, r.answered_at,
                                    (SELECT max(m.uploaded_at) FROM ordering.production_order_sample_media m
                                      WHERE m.sample_round_id = r.id) AS media_at,
                                    EXISTS (SELECT 1 FROM ordering.production_order_sample_round_line rl
                                             WHERE rl.sample_round_id = r.id AND rl.result IS NULL
                                               AND NOT EXISTS (""" + SHOWN_BY_MEDIA + """
                                                              )) AS needs_media
                               FROM ordering.production_order_sample_round r
                              ORDER BY r.production_order_id, r.round_no DESC) l ON l.production_order_id = p.id""";
        var ids = entityManager.createNativeQuery("SELECT p.id\n" + from + "\n" + where
                + " ORDER BY " + LAST_TOUCHED + " DESC, p.id DESC LIMIT :size OFFSET :offset");
        var count = entityManager.createNativeQuery("SELECT count(*)\n" + from + "\n" + where);
        for (var query : List.of(ids, count)) {
            if (producerId != null) {
                query.setParameter("producer", producerId);
            }
            if (customerId != null) {
                query.setParameter("customer", customerId);
            }
            if (warehouseIds != null && !warehouseIds.isEmpty()) {
                query.setParameter("warehouses", warehouseIds);
            }
        }
        @SuppressWarnings("unchecked")
        List<UUID> found = ids.setParameter("size", size).setParameter("offset", (long) page * size).getResultList();
        return new IdPage(found, ((Number) count.getSingleResult()).longValue());
    }

    @Override
    public List<ReminderDue> claimReminders(Instant openedBefore, LocalDate today, int limit) {
        @SuppressWarnings("unchecked")
        List<Object> rows = typed("""
                        UPDATE ordering.production_order_sample_round r
                           SET last_reminded_on = :today, reminder_count = r.reminder_count + 1
                          FROM ordering.production_order p
                         WHERE p.id = r.production_order_id
                           AND r.id IN (SELECT w.id FROM ordering.production_order_sample_round w
                                          JOIN ordering.production_order wp ON wp.id = w.production_order_id
                                         WHERE w.result IS NULL AND wp.status = 'SAMPLE_PENDING'
                                           AND w.opened_at < :openedBefore
                                           AND (w.last_reminded_on IS NULL OR w.last_reminded_on < :today)
                                           AND EXISTS (SELECT 1 FROM ordering.production_order_sample_round_line rl
                                                        WHERE rl.sample_round_id = w.id AND rl.result IS NULL
                                                          AND EXISTS (""" + SHOWN_BY_MEDIA + """
                                                                     ))
                                         ORDER BY w.opened_at, w.id
                                         LIMIT :limit
                                           FOR UPDATE OF w SKIP LOCKED)
                        RETURNING r.id, r.production_order_id, p.code, p.customer_id, r.round_no, r.opened_at,
                                  r.reminder_count""")
                .setParameter("today", today, LocalDate.class)
                .setParameter("openedBefore", openedBefore, Instant.class)
                .setParameter("limit", limit)
                .getResultList();
        return ((List<?>) rows).stream().map(Object[].class::cast).map(row -> new ReminderDue((UUID) row[0], (UUID) row[1], (String) row[2], (UUID) row[3],
                ((Number) row[4]).intValue(), instant(row[5]), ((Number) row[6]).intValue())).toList();
    }

    /**
     * Audit P1/P4: a photo or video of round {@code rl.sample_round_id} shows the SKU {@code rl} - one of that SKU, or a
     * legacy one of the whole round ({@code SampleRound.Media#shows}). The body of an EXISTS over the round's line
     * {@code rl}.
     */
    private static final String SHOWN_BY_MEDIA = """
            SELECT 1 FROM ordering.production_order_sample_media m
             WHERE m.sample_round_id = rl.sample_round_id
               AND (m.production_order_line_id IS NULL OR m.production_order_line_id = rl.production_order_line_id)""";

    @Override
    public void insert(SampleRound round) {
        typed("""
                        INSERT INTO ordering.production_order_sample_round (id, production_order_id, round_no,
                                                                            reprint_reason, opened_by, opened_at,
                                                                            physical_sample_sent_on)
                        VALUES (:id, :order, :no, :reason, :by, :at, :sentOn)""")
                .setParameter("id", round.id())
                .setParameter("order", round.productionOrderId())
                .setParameter("no", round.roundNo())
                .setParameter("reason", round.reprintReason() == null ? null : round.reprintReason().name(),
                        String.class)
                .setParameter("by", round.openedBy())
                .setParameter("at", round.openedAt())
                .setParameter("sentOn", round.physicalSampleSentOn(), LocalDate.class)
                .executeUpdate();
        // The SKUs before the photos: tg_production_order_sample_media finds each photo's SKU in the round.
        for (SampleRound.Line line : round.lines()) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.production_order_sample_round_line (sample_round_id,
                                                                                     production_order_line_id)
                            VALUES (:round, :line)""")
                    .setParameter("round", round.id())
                    .setParameter("line", line.productionOrderLineId())
                    .executeUpdate();
        }
        addMedia(round.id(), round.media());
    }

    @Override
    public void update(SampleRound round) {
        // The SKUs' answers before the round's: tg_production_order_sample_round closes a round on its SKUs' answers.
        for (SampleRound.Line line : round.lines()) {
            if (line.awaitingAnswer()) {
                continue;
            }
            typed("""
                            UPDATE ordering.production_order_sample_round_line
                               SET result = :result, customer_note = :note, answered_by = :by, answered_at = :at
                             WHERE sample_round_id = :round AND production_order_line_id = :line
                               AND result IS NULL""")
                    .setParameter("result", line.result().name())
                    .setParameter("note", line.customerNote(), String.class)
                    .setParameter("by", line.answeredBy(), UUID.class)
                    .setParameter("at", line.answeredAt(), Instant.class)
                    .setParameter("round", round.id())
                    .setParameter("line", line.productionOrderLineId())
                    .executeUpdate();
        }
        typed("""
                        UPDATE ordering.production_order_sample_round
                           SET physical_sample_sent_on = :sentOn, result = :result, customer_note = :note,
                               answered_by = :by, answered_at = :at
                         WHERE id = :id""")
                .setParameter("sentOn", round.physicalSampleSentOn(), LocalDate.class)
                .setParameter("result", round.result() == null ? null : round.result().name(), String.class)
                .setParameter("note", round.customerNote(), String.class)
                .setParameter("by", round.answeredBy(), UUID.class)
                .setParameter("at", round.answeredAt(), Instant.class)
                .setParameter("id", round.id())
                .executeUpdate();
    }

    @Override
    public void addMedia(UUID roundId, List<SampleRound.Media> media) {
        for (SampleRound.Media file : media) {
            entityManager.createNativeQuery("""
                            INSERT INTO ordering.production_order_sample_media (id, sample_round_id,
                                                                                production_order_line_id, storage_key,
                                                                                file_name, content_type, size_bytes,
                                                                                uploaded_by, uploaded_at)
                            VALUES (:id, :round, :line, :key, :name, :type, :size, :by, :at)""")
                    .unwrap(NativeQuery.class)
                    .setParameter("id", file.id())
                    .setParameter("round", roundId)
                    .setParameter("line", file.productionOrderLineId(), UUID.class)
                    .setParameter("key", file.storageKey())
                    .setParameter("name", file.fileName())
                    .setParameter("type", file.contentType())
                    .setParameter("size", file.sizeBytes())
                    .setParameter("by", file.uploadedBy())
                    .setParameter("at", file.uploadedAt())
                    .executeUpdate();
        }
    }

    @Override
    public Map<String, UUID> roundsOfKeys(Collection<String> storageKeys) {
        if (storageKeys.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> found = entityManager.createNativeQuery("""
                        SELECT storage_key, sample_round_id FROM ordering.production_order_sample_media
                         WHERE storage_key IN (:keys)""")
                .setParameter("keys", storageKeys)
                .getResultList();
        Map<String, UUID> rounds = new LinkedHashMap<>();
        found.forEach(row -> rounds.put((String) row[0], (UUID) row[1]));
        return rounds;
    }

    /**
     * A native statement whose parameters are bound with their type: a null bound without one goes to PostgreSQL as
     * bytea, which no date or uuid column takes.
     */
    @SuppressWarnings("unchecked")
    private NativeQuery<Object> typed(String sql) {
        return entityManager.createNativeQuery(sql).unwrap(NativeQuery.class);
    }

    private Map<UUID, List<SampleRound.Media>> mediaOf(List<UUID> roundIds) {
        if (roundIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT id, sample_round_id, storage_key, file_name, content_type, size_bytes, uploaded_by,
                               uploaded_at, production_order_line_id
                          FROM ordering.production_order_sample_media
                         WHERE sample_round_id IN (:ids) ORDER BY uploaded_at, id""")
                .setParameter("ids", roundIds)
                .getResultList();
        return rows.stream().collect(Collectors.groupingBy(row -> (UUID) row[1], LinkedHashMap::new,
                Collectors.mapping(row -> new SampleRound.Media((UUID) row[0], (UUID) row[8], (String) row[2],
                        (String) row[3],
                        (String) row[4], ((Number) row[5]).longValue(), (UUID) row[6], instant(row[7])),
                        Collectors.toList())));
    }

    /** The SKUs of each round, by SKU. */
    private Map<UUID, List<SampleRound.Line>> linesOf(List<UUID> roundIds) {
        if (roundIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT rl.sample_round_id, rl.production_order_line_id, l.sku, rl.result, rl.customer_note,
                               rl.answered_by, rl.answered_at
                          FROM ordering.production_order_sample_round_line rl
                          JOIN ordering.production_order_line l ON l.id = rl.production_order_line_id
                         WHERE rl.sample_round_id IN (:ids) ORDER BY rl.sample_round_id, l.sku, l.id""")
                .setParameter("ids", roundIds)
                .getResultList();
        return rows.stream().collect(Collectors.groupingBy(row -> (UUID) row[0], LinkedHashMap::new,
                Collectors.mapping(row -> new SampleRound.Line((UUID) row[1], (String) row[2],
                        row[3] == null ? null : SampleRound.Result.valueOf((String) row[3]), (String) row[4],
                        (UUID) row[5], instant(row[6])), Collectors.toList())));
    }

    private static LocalDate date(Object value) {
        return switch (value) {
            case null -> null;
            case LocalDate d -> d;
            case Date d -> d.toLocalDate();
            default -> LocalDate.parse(value.toString());
        };
    }

    private static Instant instant(Object value) {
        return switch (value) {
            case null -> null;
            case Instant i -> i;
            case OffsetDateTime o -> o.toInstant();
            case java.sql.Timestamp t -> t.toInstant();
            default -> Instant.parse(value.toString());
        };
    }
}
