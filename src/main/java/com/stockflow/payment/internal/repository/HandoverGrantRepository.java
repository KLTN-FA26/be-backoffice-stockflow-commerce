package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.HandoverGrant;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Append grants and record revocations under the order lock; the partial unique index also prevents duplicates. */
@Repository
public class HandoverGrantRepository {
    private final NamedParameterJdbcTemplate jdbc;
    public HandoverGrantRepository(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Set<UUID> liveBatches(UUID order) {
        return Set.copyOf(jdbc.queryForList("""
                SELECT batch_id FROM payment.handover_grant WHERE order_id = :order AND revoked_at IS NULL
                """, java.util.Map.of("order", order), UUID.class));
    }

    /** The live grant of each batch of the order that has one: batch id to grant id. */
    public java.util.Map<UUID, UUID> liveGrantIds(UUID order) {
        java.util.Map<UUID, UUID> live = new java.util.HashMap<>();
        jdbc.query("""
                SELECT batch_id, id FROM payment.handover_grant WHERE order_id = :order AND revoked_at IS NULL
                """, java.util.Map.of("order", order), (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                live.put(rs.getObject("batch_id", UUID.class), rs.getObject("id", UUID.class)));
        return live;
    }

    /** The live grant of each of {@code batches} that has one, batch id to grant id; one statement for any number. */
    public java.util.Map<UUID, UUID> liveGrantIdsOfBatches(java.util.Collection<UUID> batches) {
        if (batches == null || batches.isEmpty()) return java.util.Map.of();
        java.util.Map<UUID, UUID> live = new java.util.HashMap<>();
        jdbc.query("""
                SELECT batch_id, id FROM payment.handover_grant WHERE batch_id IN (:batches) AND revoked_at IS NULL
                """, java.util.Map.of("batches", List.copyOf(Set.copyOf(batches))),
                (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                        live.put(rs.getObject("batch_id", UUID.class), rs.getObject("id", UUID.class)));
        return live;
    }

    /** How many grants {@link #list} pages through, for the same filter. */
    public long count(UUID order) {
        String where = order == null ? "" : " WHERE order_id = :order";
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM payment.handover_grant" + where,
                new MapSqlParameterSource("order", order), Long.class);
        return n == null ? 0 : n;
    }

    public void insert(HandoverGrant g) {
        jdbc.update("""
                INSERT INTO payment.handover_grant
                    (id, order_id, batch_id, reason, granted_by, granted_at, created_by, created_at, version)
                VALUES (:id, :order, :batch, :reason, :by, :at, :creator, :at, 0)
                """, new MapSqlParameterSource("id", g.id()).addValue("order", g.orderId())
                .addValue("batch", g.batchId()).addValue("reason", g.reason()).addValue("by", g.grantedBy())
                .addValue("at", Timestamp.from(g.grantedAt())).addValue("creator", g.grantedBy().toString()));
    }

    public void revoke(HandoverGrant g) {
        jdbc.update("""
                UPDATE payment.handover_grant SET revoked_by = :by, revoked_at = :at,
                    last_modified_by = :modifier, last_modified_at = :at, version = version + 1
                 WHERE id = :id AND revoked_at IS NULL
                """, new MapSqlParameterSource("id", g.id()).addValue("by", g.revokedBy())
                .addValue("at", Timestamp.from(g.revokedAt())).addValue("modifier", g.revokedBy().toString()));
    }

    public List<HandoverGrant> list(UUID order, int page, int size) {
        var params = new MapSqlParameterSource("limit", size).addValue("offset", (long) page * size);
        String where = order == null ? "" : " WHERE order_id = :order";
        params.addValue("order", order);
        return jdbc.query("SELECT * FROM payment.handover_grant" + where
                + " ORDER BY granted_at DESC, id DESC LIMIT :limit OFFSET :offset", params, ROW);
    }

    /** The batch's live grant: at most one, {@code uk_handover_grant_live_batch}. */
    public java.util.Optional<HandoverGrant> live(UUID order, UUID batch) {
        return jdbc.query("""
                SELECT * FROM payment.handover_grant
                 WHERE order_id = :order AND batch_id = :batch AND revoked_at IS NULL
                """, new MapSqlParameterSource("order", order).addValue("batch", batch), ROW).stream().findFirst();
    }

    private static final org.springframework.jdbc.core.RowMapper<HandoverGrant> ROW = (rs, n) -> new HandoverGrant(
            rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class), rs.getObject("batch_id", UUID.class),
            rs.getString("reason"), rs.getObject("granted_by", UUID.class), rs.getTimestamp("granted_at").toInstant(),
            rs.getObject("revoked_by", UUID.class),
            rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toInstant());
}
