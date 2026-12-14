package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.CustomerCredit;
import com.stockflow.payment.internal.domain.CustomerMoneyBook;
import com.stockflow.payment.internal.domain.CustomerPayable;
import org.springframework.dao.OptimisticLockingFailureException;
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
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link CustomerMoneyBook} and {@link CustomerCreditSearch} over {@code payment.customer_payable},
 * {@code payment.customer_credit} and the reduction rows of {@code payment.installment_reduction}, in plain SQL as the
 * settlements are ({@link SettlementBookAdapter}): rows written in the order's transaction, after the installments the
 * same unit of work saved and flushed, each update guarded by its version.
 */
@Repository
class CustomerMoneyBookAdapter implements CustomerMoneyBook, CustomerCreditSearch {

    private static final String PAYABLE_COLUMNS = """
            id, order_id, customer_id, order_number, currency, source_kind, settlement_id, reduction_id,
            failure_case_id, fee_installment_id, amount, choice, choice_source, chosen_by, chosen_at, choice_note,
            credit_id, cancelled_at, created_at, version""";

    private static final String CREDIT_COLUMNS = """
            id, code, customer_id, source_order_id, source_order_number, payable_id, currency, amount, used_amount,
            refunded_amount, status, created_by_user, refunded_at, refunded_by, refund_reason, created_at, version""";

    private static final RowMapper<CustomerPayable> PAYABLE = (rs, n) -> new CustomerPayable(
            rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
            rs.getObject("customer_id", UUID.class), rs.getString("order_number"), rs.getString("currency"),
            CustomerPayable.SourceKind.valueOf(rs.getString("source_kind")), rs.getObject("settlement_id", UUID.class),
            rs.getObject("reduction_id", UUID.class), rs.getObject("failure_case_id", UUID.class),
            rs.getObject("fee_installment_id", UUID.class), whole(rs.getBigDecimal("amount")),
            rs.getString("choice") == null ? null : CustomerPayable.Choice.valueOf(rs.getString("choice")),
            rs.getString("choice_source") == null ? null
                    : CustomerPayable.ChoiceSource.valueOf(rs.getString("choice_source")),
            rs.getObject("chosen_by", UUID.class), instant(rs.getTimestamp("chosen_at")), rs.getString("choice_note"),
            rs.getObject("credit_id", UUID.class), instant(rs.getTimestamp("cancelled_at")),
            instant(rs.getTimestamp("created_at")), rs.getLong("version"));

    private static final RowMapper<CustomerCredit> CREDIT = (rs, n) -> new CustomerCredit(
            rs.getObject("id", UUID.class), rs.getString("code"), rs.getObject("customer_id", UUID.class),
            rs.getObject("source_order_id", UUID.class), rs.getString("source_order_number"),
            rs.getObject("payable_id", UUID.class), rs.getString("currency"), whole(rs.getBigDecimal("amount")),
            whole(rs.getBigDecimal("used_amount")), whole(rs.getBigDecimal("refunded_amount")),
            CustomerCredit.Status.valueOf(rs.getString("status")), rs.getObject("created_by_user", UUID.class),
            instant(rs.getTimestamp("refunded_at")), rs.getObject("refunded_by", UUID.class),
            rs.getString("refund_reason"), instant(rs.getTimestamp("created_at")), rs.getLong("version"));

    private final NamedParameterJdbcTemplate jdbc;

    CustomerMoneyBookAdapter(JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    // ---- payables ---------------------------------------------------------------------------------------------------

    @Override
    public void insert(CustomerPayable p) {
        jdbc.update("""
                        INSERT INTO payment.customer_payable (id, order_id, customer_id, order_number, currency,
                               source_kind, settlement_id, reduction_id, failure_case_id, fee_installment_id, amount,
                               created_at, created_by)
                        VALUES (:id, :order, :customer, :number, :currency, :kind, :settlement, :reduction, :failure,
                                :fee, :amount, :at, 'system')""",
                new MapSqlParameterSource("id", p.id()).addValue("order", p.orderId())
                        .addValue("customer", p.customerId()).addValue("number", p.orderNumber())
                        .addValue("currency", p.currency()).addValue("kind", p.sourceKind().name())
                        .addValue("settlement", p.settlementId()).addValue("reduction", p.reductionId())
                        .addValue("failure", p.failureCaseId()).addValue("fee", p.feeInstallmentId())
                        .addValue("amount", p.amount())
                        .addValue("at", utc(p.createdAt() == null ? Instant.now() : p.createdAt())));
    }

    @Override
    public void update(CustomerPayable p) {
        int updated = jdbc.update("""
                        UPDATE payment.customer_payable
                           SET source_kind = :kind, failure_case_id = :failure, choice = :choice,
                               choice_source = :source, chosen_by = :by, chosen_at = :at, choice_note = :note,
                               credit_id = :credit, cancelled_at = :cancelled, version = version + 1,
                               last_modified_at = now()
                         WHERE id = :id AND version = :version""",
                new MapSqlParameterSource("id", p.id()).addValue("version", p.version())
                        .addValue("kind", p.sourceKind().name()).addValue("failure", p.failureCaseId())
                        .addValue("choice", p.choice() == null ? null : p.choice().name())
                        .addValue("source", p.choiceSource() == null ? null : p.choiceSource().name())
                        .addValue("by", p.chosenBy()).addValue("at", utc(p.chosenAt()))
                        .addValue("note", p.choiceNote()).addValue("credit", p.creditId())
                        .addValue("cancelled", utc(p.cancelledAt())));
        if (updated != 1) {
            throw new OptimisticLockingFailureException("Payable %s changed since it was read".formatted(p.id()));
        }
    }

    @Override
    public Optional<CustomerPayable> findPayable(UUID id) {
        return jdbc.query("SELECT " + PAYABLE_COLUMNS + " FROM payment.customer_payable WHERE id = :id",
                new MapSqlParameterSource("id", id), PAYABLE).stream().findFirst();
    }

    @Override
    public Optional<CustomerPayable> lockPayable(UUID id) {
        return jdbc.query("SELECT " + PAYABLE_COLUMNS + " FROM payment.customer_payable WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", id), PAYABLE).stream().findFirst();
    }

    @Override
    public List<CustomerPayable> payablesOf(UUID orderId) {
        return jdbc.query("SELECT " + PAYABLE_COLUMNS
                        + " FROM payment.customer_payable WHERE order_id = :order ORDER BY created_at, id",
                new MapSqlParameterSource("order", orderId), PAYABLE);
    }

    @Override
    public List<CustomerPayable> payables(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT " + PAYABLE_COLUMNS + " FROM payment.customer_payable WHERE id IN (:ids)",
                new MapSqlParameterSource("ids", ids), PAYABLE);
    }

    @Override
    public Optional<CustomerPayable> payableOfSettlement(UUID settlementId) {
        return jdbc.query("SELECT " + PAYABLE_COLUMNS + " FROM payment.customer_payable WHERE settlement_id = :id",
                new MapSqlParameterSource("id", settlementId), PAYABLE).stream().findFirst();
    }

    // ---- credits ----------------------------------------------------------------------------------------------------

    @Override
    public String nextCreditCode() {
        Long next = jdbc.getJdbcTemplate().queryForObject("SELECT nextval('payment.customer_credit_number_seq')",
                Long.class);
        return "KT-%06d".formatted(next == null ? 0 : next);
    }

    @Override
    public void insert(CustomerCredit c) {
        jdbc.update("""
                        INSERT INTO payment.customer_credit (id, code, customer_id, source_order_id, source_order_number,
                               payable_id, currency, amount, used_amount, refunded_amount, status, created_by_user,
                               created_at, created_by)
                        VALUES (:id, :code, :customer, :order, :number, :payable, :currency, :amount, 0, 0, 'OPEN',
                                :by, :at, 'system')""",
                new MapSqlParameterSource("id", c.id()).addValue("code", c.code())
                        .addValue("customer", c.customerId()).addValue("order", c.sourceOrderId())
                        .addValue("number", c.sourceOrderNumber()).addValue("payable", c.payableId())
                        .addValue("currency", c.currency()).addValue("amount", c.amount())
                        .addValue("by", c.createdBy())
                        .addValue("at", utc(c.createdAt() == null ? Instant.now() : c.createdAt())));
    }

    @Override
    public void update(CustomerCredit c) {
        int updated = jdbc.update("""
                        UPDATE payment.customer_credit
                           SET used_amount = :used, refunded_amount = :refunded, status = :status,
                               refunded_at = :refundedAt, refunded_by = :refundedBy, refund_reason = :reason,
                               version = version + 1, last_modified_at = now()
                         WHERE id = :id AND version = :version""",
                new MapSqlParameterSource("id", c.id()).addValue("version", c.version())
                        .addValue("used", c.usedAmount()).addValue("refunded", c.refundedAmount())
                        .addValue("status", c.status().name()).addValue("refundedAt", utc(c.refundedAt()))
                        .addValue("refundedBy", c.refundedBy()).addValue("reason", c.refundReason()));
        if (updated != 1) {
            throw new OptimisticLockingFailureException("Credit %s changed since it was read".formatted(c.code()));
        }
    }

    @Override
    public Optional<CustomerCredit> findCredit(UUID id) {
        return jdbc.query("SELECT " + CREDIT_COLUMNS + " FROM payment.customer_credit WHERE id = :id",
                new MapSqlParameterSource("id", id), CREDIT).stream().findFirst();
    }

    @Override
    public Optional<CustomerCredit> lockCredit(UUID id) {
        return jdbc.query("SELECT " + CREDIT_COLUMNS + " FROM payment.customer_credit WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", id), CREDIT).stream().findFirst();
    }

    @Override
    public List<CustomerCredit> creditsOfOrder(UUID sourceOrderId) {
        return jdbc.query("SELECT " + CREDIT_COLUMNS
                        + " FROM payment.customer_credit WHERE source_order_id = :order ORDER BY created_at, id",
                new MapSqlParameterSource("order", sourceOrderId), CREDIT);
    }

    @Override
    public List<CreditUse> usesOf(UUID creditId) {
        return jdbc.query("""
                        SELECT r.id, r.status, i.id AS installment_id, i.order_id, i.order_number, i.contract_number,
                               i.seq, i.name, r.amount, r.recorded_at, r.voided_at
                          FROM payment.payment_receipt r
                          JOIN payment.payment_receipt_line l ON l.receipt_id = r.id
                          JOIN payment.installment i ON i.id = l.installment_id
                         WHERE r.customer_credit_id = :credit AND r.kind = 'OFFSET'
                         ORDER BY r.recorded_at, r.id""",
                new MapSqlParameterSource("credit", creditId),
                (rs, n) -> new CreditUse(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6), rs.getInt(7), rs.getString(8),
                        whole(rs.getBigDecimal(9)), instant(rs.getTimestamp(10)), instant(rs.getTimestamp(11))));
    }

    @Override
    public CreditSummary summaryOf(UUID customerId) {
        return jdbc.query("""
                        SELECT count(*) FILTER (WHERE status = 'OPEN'),
                               COALESCE(SUM(amount - used_amount - refunded_amount) FILTER (WHERE status = 'OPEN'), 0)
                          FROM payment.customer_credit WHERE customer_id = :customer""",
                new MapSqlParameterSource("customer", customerId),
                (rs, n) -> new CreditSummary(customerId, rs.getInt(1), whole(rs.getBigDecimal(2))))
                .stream().findFirst().orElse(new CreditSummary(customerId, 0, BigDecimal.ZERO));
    }

    @Override
    public Map<UUID, BigDecimal> remainingByCustomer(Collection<UUID> customerIds) {
        Map<UUID, BigDecimal> remaining = new HashMap<>();
        if (customerIds == null || customerIds.isEmpty()) {
            return remaining;
        }
        jdbc.query("""
                        SELECT customer_id, SUM(amount - used_amount - refunded_amount)
                          FROM payment.customer_credit
                         WHERE status = 'OPEN' AND customer_id IN (:customers)
                         GROUP BY customer_id""",
                new MapSqlParameterSource("customers", customerIds),
                rs -> {
                    remaining.put(rs.getObject(1, UUID.class), whole(rs.getBigDecimal(2)));
                });
        return remaining;
    }

    @Override
    public Page<CustomerCredit> credits(UUID customerId, CustomerCredit.Status status, UUID sourceOrderId,
                                        Pageable pageable) {
        String where = " " + """
                WHERE (CAST(:customer AS UUID) IS NULL OR customer_id = :customer)
                   AND (CAST(:status AS VARCHAR) IS NULL OR status = :status)
                   AND (CAST(:order AS UUID) IS NULL OR source_order_id = :order)""";
        MapSqlParameterSource params = new MapSqlParameterSource("customer", customerId)
                .addValue("status", status == null ? null : status.name()).addValue("order", sourceOrderId)
                .addValue("limit", pageable.getPageSize()).addValue("offset", pageable.getOffset());
        Long total = jdbc.queryForObject("SELECT count(*) FROM payment.customer_credit" + where, params, Long.class);
        List<CustomerCredit> content = jdbc.query("SELECT " + CREDIT_COLUMNS + " FROM payment.customer_credit" + where
                + " ORDER BY coalesce(last_modified_at, created_at) DESC, id DESC LIMIT :limit OFFSET :offset", params,
                CREDIT);
        return new PageImpl<>(content, pageable, total == null ? 0 : total);
    }

    // ---- reductions -------------------------------------------------------------------------------------------------

    @Override
    public void insertReduction(UUID reductionId, UUID installmentId, BigDecimal amount) {
        jdbc.update("""
                        INSERT INTO payment.installment_reduction (id, reduction_id, installment_id, amount)
                        VALUES (:id, :reduction, :installment, :amount)""",
                new MapSqlParameterSource("id", com.stockflow.common.id.Identifiers.newId())
                        .addValue("reduction", reductionId).addValue("installment", installmentId)
                        .addValue("amount", amount));
    }

    @Override
    public boolean reductionSettled(UUID reductionId) {
        Boolean settled = jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM payment.installment_reduction WHERE reduction_id = :reduction)
                            OR EXISTS (SELECT 1 FROM payment.customer_payable WHERE reduction_id = :reduction)""",
                new MapSqlParameterSource("reduction", reductionId), Boolean.class);
        return Boolean.TRUE.equals(settled);
    }

    // ---- figures ----------------------------------------------------------------------------------------------------

    @Override
    public RefundFigures figuresOf(UUID orderId) {
        return figuresOf(List.of(orderId)).getOrDefault(orderId, RefundFigures.NONE);
    }

    @Override
    public Map<UUID, RefundFigures> figuresOf(Collection<UUID> orderIds) {
        Map<UUID, RefundFigures> figures = new HashMap<>();
        if (orderIds == null || orderIds.isEmpty()) {
            return figures;
        }
        jdbc.query("""
                        SELECT o.order_id,
                               COALESCE((SELECT SUM(p.amount) FROM payment.customer_payable p
                                          WHERE p.order_id = o.order_id AND p.cancelled_at IS NULL), 0),
                               COALESCE((SELECT SUM(r.amount) FROM payment.refund_record r
                                          WHERE r.order_id = o.order_id AND r.status = 'RECORDED'), 0),
                               COALESCE((SELECT SUM(c.amount - c.refunded_amount) FROM payment.customer_credit c
                                          WHERE c.source_order_id = o.order_id), 0)
                          FROM (SELECT DISTINCT order_id FROM payment.customer_payable WHERE order_id IN (:orders)) o""",
                new MapSqlParameterSource("orders", orderIds),
                rs -> {
                    figures.put(rs.getObject(1, UUID.class), new RefundFigures(whole(rs.getBigDecimal(2)),
                            whole(rs.getBigDecimal(3)), whole(rs.getBigDecimal(4))));
                });
        return figures;
    }

    /** A whole amount as stored (numeric(19,4), whole by its CHECK), without the four zero decimals. */
    private static BigDecimal whole(BigDecimal value) {
        return value == null ? null : value.setScale(0, java.math.RoundingMode.UNNECESSARY);
    }

    private static OffsetDateTime utc(Instant at) {
        return at == null ? null : OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
