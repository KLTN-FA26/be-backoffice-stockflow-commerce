package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.OrderRefund;
import com.stockflow.payment.internal.domain.OrderSettlement;
import com.stockflow.payment.internal.domain.RefundRecord;
import com.stockflow.payment.internal.domain.SettlementBook;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@link SettlementBook} and {@link RefundSearch} over {@code payment.order_settlement},
 * {@code payment.installment_reduction} and {@code payment.refund_record}, in plain SQL: a settlement is written once
 * and never changed, and a refund record only ever moves to VOIDED, so there is no aggregate state for an ORM to track.
 * The statements run on the transaction's connection, after the installments the same unit of work saved and flushed.
 */
@Repository
class SettlementBookAdapter implements SettlementBook, RefundSearch {

    private static final String SETTLEMENT_COLUMNS = """
            id, order_id, contract_id, customer_id, order_number, contract_number, kind, source_id, currency,
            collected_amount, closed_amount, reduced_amount, surplus_amount, fee_amount, fee_percent, fee_reason,
            fee_detail, fee_covered_amount, refundable_amount, fee_owed_amount, fee_installment_id, settled_by,
            settled_at, shipment_id, shipping_fee_waived_amount, carried_to_fee_amount, fee_bearer,
            company_fee_amount, returned_goods_amount""";

    private static final String RECORD_COLUMNS = """
            id, order_id, customer_id, order_number, amount, currency, refunded_on, reference, note, status, recorded_by,
            recorded_at, voided_by, voided_at, void_reason, payee_account_number, payee_bank_name,
            payee_account_holder""";

    private final NamedParameterJdbcTemplate jdbc;

    SettlementBookAdapter(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    // ---- settlements ------------------------------------------------------------------------------------------------

    @Override
    public Optional<OrderSettlement> find(OrderSettlement.Kind kind, UUID sourceId) {
        List<OrderSettlement> found = settlements("kind = :kind AND source_id = :source",
                new MapSqlParameterSource("kind", kind.name()).addValue("source", sourceId));
        return found.stream().findFirst();
    }

    @Override
    public Optional<OrderSettlement> findOfShipment(UUID shipmentId) {
        return settlements("kind = 'SHIPMENT_RETURNED' AND shipment_id = :shipment",
                new MapSqlParameterSource("shipment", shipmentId)).stream().findFirst();
    }

    @Override
    public List<OrderSettlement> ofOrder(UUID orderId) {
        return settlements("order_id = :order", new MapSqlParameterSource("order", orderId));
    }

    private List<OrderSettlement> settlements(String where, MapSqlParameterSource params) {
        List<Object[]> rows = jdbc.query("SELECT " + SETTLEMENT_COLUMNS + " FROM payment.order_settlement WHERE "
                + where + " ORDER BY settled_at, id", params, (rs, n) -> {
            Object[] row = new Object[29];
            for (int i = 0; i < row.length; i++) {
                row[i] = rs.getObject(i + 1);
            }
            return row;
        });
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<OrderSettlement.Reduction>> reductions = jdbc.query("""
                        SELECT settlement_id, installment_id, amount FROM payment.installment_reduction
                         WHERE settlement_id IN (:ids) ORDER BY created_at, id""",
                new MapSqlParameterSource("ids", rows.stream().map(row -> (UUID) row[0]).toList()),
                (rs, n) -> Map.entry(rs.getObject(1, UUID.class), new OrderSettlement.Reduction(
                        rs.getObject(2, UUID.class), rs.getBigDecimal(3))))
                .stream().collect(Collectors.groupingBy(Map.Entry::getKey,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        List<OrderSettlement> settlements = new ArrayList<>();
        for (Object[] r : rows) {
            UUID id = (UUID) r[0];
            settlements.add(new OrderSettlement(id, (UUID) r[1], (UUID) r[2], (UUID) r[3], (String) r[4],
                    (String) r[5], OrderSettlement.Kind.valueOf((String) r[6]), (UUID) r[7], (String) r[8],
                    (BigDecimal) r[9], (BigDecimal) r[10], (BigDecimal) r[11], (BigDecimal) r[12], (BigDecimal) r[13],
                    terms((BigDecimal) r[14], ((BigDecimal) r[13]).add((BigDecimal) r[27]), (String) r[15],
                            (String) r[16], (String) r[26]),
                    (BigDecimal) r[17], (BigDecimal) r[18], (BigDecimal) r[19], (UUID) r[20], (UUID) r[21],
                    instant(r[22]), reductions.getOrDefault(id, List.of()), (UUID) r[23], (BigDecimal) r[24],
                    (BigDecimal) r[25]).withReturnedGoods((BigDecimal) r[28]));
        }
        return settlements;
    }

    /**
     * The fee's terms as stored: a share, or an agreed amount with its reason and detail, or none - and who bears it.
     * {@code fee} is the fee as entered: what the customer is charged plus what the company bears (D50).
     */
    private static OrderSettlement.Fee terms(BigDecimal percent, BigDecimal fee, String reason, String detail,
                                             String bearer) {
        com.stockflow.payment.api.FeeBearer who = bearer == null ? null
                : com.stockflow.payment.api.FeeBearer.valueOf(bearer);
        if (percent != null) {
            return new OrderSettlement.Fee(percent, null, null, null, who);
        }
        return reason == null ? OrderSettlement.Fee.none() : new OrderSettlement.Fee(null, fee, reason, detail, who);
    }

    @Override
    public void save(OrderSettlement s) {
        OrderSettlement.Fee terms = s.feeTerms();
        jdbc.update("INSERT INTO payment.order_settlement (" + SETTLEMENT_COLUMNS + """
                        , version, created_at, created_by)
                        VALUES (:id, :order, :contract, :customer, :orderNumber, :contractNumber, :kind, :source,
                                :currency, :collected, :closed, :reduced, :surplus, :fee, :percent, :reason, :detail,
                                :covered, :refundable, :owed, :feeItem, :by, :at, :shipment, :waived, :carried, :bearer,
                                :companyFee, :returnedGoods, 0, NOW(), :createdBy)""",
                new MapSqlParameterSource("id", s.id())
                        .addValue("order", s.orderId())
                        .addValue("contract", s.contractId())
                        .addValue("customer", s.customerId())
                        .addValue("orderNumber", s.orderNumber())
                        .addValue("contractNumber", s.contractNumber())
                        .addValue("kind", s.kind().name())
                        .addValue("source", s.sourceId())
                        .addValue("currency", s.currency())
                        .addValue("collected", s.collected())
                        .addValue("closed", s.closed())
                        .addValue("reduced", s.reduced())
                        .addValue("surplus", s.surplus())
                        .addValue("fee", s.fee())
                        .addValue("percent", terms.percent())
                        .addValue("reason", terms.reason())
                        .addValue("detail", terms.detail())
                        .addValue("covered", s.feeCovered())
                        .addValue("refundable", s.refundable())
                        .addValue("owed", s.feeOwed())
                        .addValue("feeItem", s.feeItemId())
                        .addValue("by", s.settledBy())
                        .addValue("at", utc(s.settledAt()))
                        .addValue("shipment", s.shipmentId())
                        .addValue("waived", s.shippingFeeWaived())
                        .addValue("carried", s.carriedToFee())
                        .addValue("bearer", s.feeBearer() == null ? null : s.feeBearer().name(),
                                java.sql.Types.VARCHAR)
                        .addValue("companyFee", s.companyFee())
                        .addValue("returnedGoods", s.returnedGoods())
                        .addValue("createdBy", s.settledBy() == null ? "system" : s.settledBy().toString()));
        for (OrderSettlement.Reduction reduction : s.reductions()) {
            jdbc.update("""
                            INSERT INTO payment.installment_reduction (id, settlement_id, installment_id, amount)
                            VALUES (:id, :settlement, :installment, :amount)""",
                    new MapSqlParameterSource("id", com.stockflow.common.id.Identifiers.newId())
                            .addValue("settlement", s.id())
                            .addValue("installment", reduction.installmentId())
                            .addValue("amount", reduction.amount()));
        }
    }

    // ---- refund records ---------------------------------------------------------------------------------------------

    private static final RowMapper<RefundRecord> RECORD = (rs, n) -> new RefundRecord(rs.getObject(1, UUID.class),
            rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getBigDecimal(5),
            rs.getString(6), rs.getObject(7, java.time.LocalDate.class), rs.getString(8), rs.getString(9),
            RefundRecord.Status.valueOf(rs.getString(10)), rs.getObject(11, UUID.class), instant(rs.getTimestamp(12)),
            rs.getObject(13, UUID.class), instant(rs.getTimestamp(14)), rs.getString(15),
            RefundRecord.PayeeAccount.of(rs.getString(16), rs.getString(17), rs.getString(18)));

    @Override
    public RefundRecord record(RefundRecord r) {
        jdbc.update("INSERT INTO payment.refund_record (" + RECORD_COLUMNS + """
                        , version, created_at, created_by)
                        VALUES (:id, :order, :customer, :orderNumber, :amount, :currency, :refundedOn, :reference,
                                :note, :status, :by, :at, NULL, NULL, NULL, :payeeNumber, :payeeBank,
                                :payeeHolder, 0, NOW(), :createdBy)""",
                new MapSqlParameterSource("id", r.id())
                        .addValue("order", r.orderId())
                        .addValue("customer", r.customerId())
                        .addValue("orderNumber", r.orderNumber())
                        .addValue("amount", r.amount())
                        .addValue("currency", r.currency())
                        .addValue("refundedOn", r.refundedOn())
                        .addValue("reference", r.reference())
                        .addValue("note", r.note())
                        .addValue("status", r.status().name())
                        .addValue("by", r.recordedBy())
                        .addValue("at", utc(r.recordedAt()))
                        .addValue("payeeNumber", r.payeeAccount() == null ? null
                                : r.payeeAccount().accountNumber(), java.sql.Types.VARCHAR)
                        .addValue("payeeBank", r.payeeAccount() == null ? null : r.payeeAccount().bankName(),
                                java.sql.Types.VARCHAR)
                        .addValue("payeeHolder", r.payeeAccount() == null ? null
                                : r.payeeAccount().accountHolder(), java.sql.Types.VARCHAR)
                        .addValue("createdBy", r.recordedBy().toString()));
        return r;
    }

    @Override
    public RefundRecord saveVoided(RefundRecord r) {
        jdbc.update("""
                        UPDATE payment.refund_record
                           SET status = :status, voided_by = :by, voided_at = :at, void_reason = :reason,
                               version = version + 1, last_modified_at = NOW(), last_modified_by = :modifiedBy
                         WHERE id = :id""",
                new MapSqlParameterSource("status", r.status().name())
                        .addValue("by", r.voidedBy())
                        .addValue("at", utc(r.voidedAt()))
                        .addValue("reason", r.voidReason())
                        .addValue("modifiedBy", r.voidedBy().toString())
                        .addValue("id", r.id()));
        return r;
    }

    @Override
    public Optional<RefundRecord> findRecord(UUID id) {
        return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM payment.refund_record WHERE id = :id",
                new MapSqlParameterSource("id", id), RECORD).stream().findFirst();
    }

    @Override
    public Optional<RefundRecord> lockRecord(UUID id) {
        return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM payment.refund_record WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", id), RECORD).stream().findFirst();
    }

    @Override
    public List<RefundRecord> recordsOf(UUID orderId) {
        return jdbc.query("SELECT " + RECORD_COLUMNS + " FROM payment.refund_record WHERE order_id = :order "
                + "ORDER BY recorded_at, id", new MapSqlParameterSource("order", orderId), RECORD);
    }

    @Override
    public boolean refundReferenceInUse(String reference) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM payment.refund_record
                                        WHERE reference = :reference AND status = 'RECORDED')""",
                new MapSqlParameterSource("reference", reference.strip()), Boolean.class));
    }

    // ---- search -----------------------------------------------------------------------------------------------------

    @Override
    public Page<RefundRecord> records(UUID customerId, UUID orderId, RefundRecord.Status status, Pageable pageable) {
        // The leading space is written out: a text block strips the indentation its lines share, and with " WHERE" the
        // least indented line, that space went too - "payment.refund_recordWHERE", a 500 on every call (demo run 24/11).
        String where = " " + """
                WHERE (CAST(:customer AS UUID) IS NULL OR customer_id = :customer)
                   AND (CAST(:order AS UUID) IS NULL OR order_id = :order)
                   AND (CAST(:status AS VARCHAR) IS NULL OR status = :status)""";
        MapSqlParameterSource params = new MapSqlParameterSource("customer", customerId).addValue("order", orderId)
                .addValue("status", status == null ? null : status.name())
                .addValue("limit", pageable.getPageSize()).addValue("offset", pageable.getOffset());
        long total = count("SELECT count(*) FROM payment.refund_record" + where, params);
        List<RefundRecord> content = jdbc.query("SELECT " + RECORD_COLUMNS + " FROM payment.refund_record" + where
                + " ORDER BY coalesce(last_modified_at, created_at) DESC, id DESC LIMIT :limit OFFSET :offset", params, RECORD);
        return new PageImpl<>(content, pageable, total);
    }

    @Override
    public Page<OrderRefund> orderRefunds(UUID customerId, java.util.Collection<UUID> customerIds, Boolean outstanding,
                                          Pageable pageable) {
        if (customerIds != null && customerIds.isEmpty()) {
            throw new IllegalArgumentException(
                    "No customer to list: a caller who answers for none is answered without a read");
        }
        // P8 (15 §5.2, BR-39): an order's refund is its payables in force (every settlement's refundable, a reduction's
        // excess), less the refunds recorded, less what the customer kept as a credit.
        String from = """
                  FROM (SELECT p.order_id, MAX(p.order_number) AS order_number, MAX(CAST(p.customer_id AS VARCHAR))
                               AS customer_id, MAX(p.currency) AS currency,
                               SUM(p.amount) FILTER (WHERE p.cancelled_at IS NULL) AS refundable,
                               COALESCE((SELECT SUM(r.amount) FROM payment.refund_record r
                                          WHERE r.order_id = p.order_id AND r.status = 'RECORDED'), 0) AS refunded,
                               COALESCE((SELECT SUM(c.amount - c.refunded_amount) FROM payment.customer_credit c
                                          WHERE c.source_order_id = p.order_id), 0) AS credited,
                               GREATEST(MAX(COALESCE(p.last_modified_at, p.created_at)),
                                        (SELECT MAX(COALESCE(r.last_modified_at, r.created_at))
                                           FROM payment.refund_record r WHERE r.order_id = p.order_id),
                                        (SELECT MAX(COALESCE(c.last_modified_at, c.created_at))
                                           FROM payment.customer_credit c WHERE c.source_order_id = p.order_id),
                                        (SELECT MAX(COALESCE(i.last_modified_at, i.created_at))
                                           FROM payment.installment i
                                          WHERE i.order_id = p.order_id
                                            AND i.milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE',
                                                                'ADDRESS_CHANGE_FEE'))) AS changed_at,
                               COALESCE((SELECT SUM(i.amount - i.reduced_amount - i.paid_amount)
                                           FROM payment.installment i
                                          WHERE i.order_id = p.order_id
                                            AND i.milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE',
                                                                'ADDRESS_CHANGE_FEE')
                                            AND i.status NOT IN ('PAID', 'CANCELLED')), 0) AS fee_owed
                          FROM payment.customer_payable p
                         WHERE (CAST(:customer AS UUID) IS NULL OR p.customer_id = :customer)%s
                         GROUP BY p.order_id
                        HAVING SUM(p.amount) FILTER (WHERE p.cancelled_at IS NULL) > 0) o
                 WHERE CAST(:outstanding AS BOOLEAN) IS NULL
                    OR (o.refunded + o.credited < o.refundable) = :outstanding"""
                // Role screens Q-10: the caller's own customers, matched in this schema (no other schema is joined).
                .formatted(customerIds == null ? "" : " AND p.customer_id = ANY(CAST(:customers AS uuid[]))");
        MapSqlParameterSource params = new MapSqlParameterSource("customer", customerId)
                .addValue("customers", customerIds == null ? null
                        : customerIds.stream().map(UUID::toString).toArray(String[]::new))
                .addValue("outstanding", outstanding)
                .addValue("limit", pageable.getPageSize()).addValue("offset", pageable.getOffset());
        long total = count("SELECT count(*)" + from, params);
        List<OrderRefund> content = jdbc.query("""
                        SELECT o.order_id, o.order_number, o.customer_id, o.currency, o.refundable, o.refunded,
                               GREATEST(o.refundable - o.refunded - o.credited, 0) AS remaining, o.fee_owed,
                               o.credited""" + from
                        // WF-05 (owner, SORT-COL-0303): the order whose refund moved last first - a settlement, a refund
                        // recorded or voided, a fee item of the order changed. Not the age of the debt (TT-4 had the oldest first).
                        + " ORDER BY o.changed_at DESC, o.order_id DESC LIMIT :limit OFFSET :offset", params,
                (rs, n) -> new OrderRefund(rs.getObject(1, UUID.class), rs.getString(2),
                        UUID.fromString(rs.getString(3)), rs.getString(4), rs.getBigDecimal(5), rs.getBigDecimal(6),
                        rs.getBigDecimal(7), rs.getBigDecimal(8), rs.getBigDecimal(9)));
        return new PageImpl<>(content, pageable, total);
    }

    private long count(String sql, MapSqlParameterSource params) {
        Long total = jdbc.queryForObject(sql, params, Long.class);
        return total == null ? 0 : total;
    }

    /** A moment as {@code timestamptz}, whatever the JVM's zone: pgjdbc binds an OffsetDateTime as one. */
    private static java.time.OffsetDateTime utc(Instant at) {
        return at == null ? null : java.time.OffsetDateTime.ofInstant(at, java.time.ZoneOffset.UTC);
    }

    private static Instant instant(Object value) {
        return switch (value) {
            case null -> null;
            case Instant i -> i;
            case Timestamp t -> t.toInstant();
            case java.time.OffsetDateTime o -> o.toInstant();
            default -> Instant.parse(value.toString());
        };
    }
}
