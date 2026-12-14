package com.stockflow.payment.internal.repository;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.AuditableEntity;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.payment.api.FinanceFigures;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link FinanceFigures} over the payment module's own tables, one statement a figure.
 *
 * <p>Each {@link InstallmentSet} is a fixed SQL condition ({@link #condition}) over {@code payment.installment}; the
 * total and the rows of a set run the same condition, so a list always adds up to its tile. Only fixed text is
 * concatenated - the conditions and the whitelisted sort columns - every value is bound.</p>
 *
 * <p>The receivable sets are word for word the receivables report's ({@code ReceivablesAdapter}): an installment after
 * delivery whose milestone came, or a fee item, not PAID and not CANCELLED, aged in whole days from its due day to
 * {@code today}; due today or later (or without a due day, which the CHECKs do not allow) is not yet due. "Overdue"
 * everywhere else is {@code payment.installment_is_overdue}, the one test {@code Installment.overdue} also makes.</p>
 */
@Component
class FinanceFiguresAdapter implements FinanceFigures {

    /** What an installment still owes, as every other reading of the module works it out. */
    private static final String OWED = "(i.amount - i.paid_amount - i.reduced_amount)";

    /** Open: not settled, not cancelled, something still owed; VND only. */
    private static final String OPEN = "i.status NOT IN ('PAID', 'CANCELLED') AND " + OWED + " > 0 AND i.currency = 'VND'";

    /** Receivable (15 §4.3 step 8): after delivery and reached, or a fee item. */
    private static final String RECEIVABLE = OPEN + " AND (i.milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', "
            + "'ADDRESS_CHANGE_FEE') OR (i.milestone = 'AFTER_DELIVERY' AND i.reached_at IS NOT NULL))";

    /** Whole days past the due day as of {@code :today}; null without a due day. */
    private static final String AGE = "(CAST(:today AS date) - i.due_date)";

    /** The rows touched last first by default (owner decision 2026-12-05: every list), as every other list. */
    static final SortWhitelist SORT = SortWhitelist.of("dueDate", "outstanding", "daysOverdue").withDefaultUpdated();

    private static final Map<String, String> SORT_COLUMNS = Map.of(
            AuditableEntity.UPDATED_SORT, "COALESCE(i.last_modified_at, i.created_at)",
            "id", "i.id",
            "dueDate", "i.due_date",
            "outstanding", OWED,
            "daysOverdue", "GREATEST(COALESCE(" + AGE + ", 0), 0)");

    private static final RowMapper<OpenItem> ITEM = (rs, n) -> new OpenItem(rs.getObject("id", UUID.class),
            rs.getObject("customer_id", UUID.class), rs.getObject("contract_id", UUID.class),
            rs.getString("contract_number"), rs.getObject("order_id", UUID.class), rs.getString("order_number"),
            rs.getString("name"), rs.getString("milestone"), rs.getString("status"), rs.getBigDecimal("amount"),
            rs.getBigDecimal("outstanding"), rs.getObject("due_date", LocalDate.class), rs.getInt("days_overdue"),
            rs.getBoolean("blocks_handover"), rs.getTimestamp("modified_at").toInstant());

    private final NamedParameterJdbcTemplate jdbc;

    FinanceFiguresAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The condition of one set; {@code :today} is bound by the caller. */
    static String condition(InstallmentSet set) {
        return switch (set) {
            case OPEN -> OPEN;
            case OVERDUE -> OPEN + " AND payment.installment_is_overdue(i.due_date, i.status, CAST(:today AS date))";
            case DUE_SOON -> OPEN + " AND ((i.due_date BETWEEN CAST(:today AS date) AND CAST(:today AS date) + "
                    + DUE_SOON_DAYS + ") OR (i.milestone = 'BEFORE_DELIVERY' AND i.reached_at IS NOT NULL))";
            case OVERDUE_RECEIVABLE -> RECEIVABLE + " AND " + AGE + " >= 1";
            case NOT_YET_DUE -> RECEIVABLE + " AND (i.due_date IS NULL OR " + AGE + " <= 0)";
            case OVERDUE_1_30 -> RECEIVABLE + " AND " + AGE + " BETWEEN 1 AND 30";
            case OVERDUE_31_60 -> RECEIVABLE + " AND " + AGE + " BETWEEN 31 AND 60";
            case OVERDUE_61_90 -> RECEIVABLE + " AND " + AGE + " BETWEEN 61 AND 90";
            case OVERDUE_OVER_90 -> RECEIVABLE + " AND " + AGE + " > 90";
            case DUE_30 -> OPEN + " AND ((i.due_date BETWEEN CAST(:today AS date) AND CAST(:today AS date) + "
                    + EXPECTED_DAYS + ") OR (i.milestone = 'BEFORE_DELIVERY' AND i.reached_at IS NOT NULL))";
            // OVERDUE's test OR DUE_SOON's test, word for word, over the same open rows.
            case DUE_OR_OVERDUE -> OPEN + " AND (payment.installment_is_overdue(i.due_date, i.status, "
                    + "CAST(:today AS date)) OR (i.due_date BETWEEN CAST(:today AS date) AND CAST(:today AS date) + "
                    + DUE_SOON_DAYS + ") OR (i.milestone = 'BEFORE_DELIVERY' AND i.reached_at IS NOT NULL))";
        };
    }

    @Override
    @Transactional(readOnly = true)
    public ItemTotals totals(InstallmentSet set, LocalDate today, UUID customerIdOrNull) {
        MapSqlParameterSource params = params(today);
        String where = where(set, customerIdOrNull, null, params);
        return jdbc.queryForObject("SELECT COALESCE(SUM(" + OWED + "), 0) AS amount, COUNT(*) AS items, "
                + "COUNT(DISTINCT i.customer_id) AS customers FROM payment.installment i WHERE " + where, params,
                (rs, n) -> new ItemTotals(rs.getBigDecimal("amount"), rs.getLong("items"), rs.getLong("customers")));
    }

    @Override
    @Transactional(readOnly = true)
    public OpenItems items(InstallmentSet set, LocalDate today, UUID customerIdOrNull, UUID contractIdOrNull,
                           int page, int size, String sort) {
        Pageable pageable = Pages.of(page, size, SORT.parse(sort));
        MapSqlParameterSource params = params(today);
        String where = where(set, customerIdOrNull, contractIdOrNull, params);
        ItemTotals totals = jdbc.queryForObject("SELECT COALESCE(SUM(" + OWED + "), 0) AS amount, COUNT(*) AS items, "
                + "COUNT(DISTINCT i.customer_id) AS customers FROM payment.installment i WHERE " + where, params,
                (rs, n) -> new ItemTotals(rs.getBigDecimal("amount"), rs.getLong("items"), rs.getLong("customers")));
        Objects.requireNonNull(totals, "totals");
        if (totals.items() == 0) {
            return new OpenItems(PageResponse.empty(pageable.getPageNumber(), pageable.getPageSize()), totals);
        }
        params.addValue("limit", pageable.getPageSize()).addValue("offset", pageable.getOffset());
        List<OpenItem> rows = jdbc.query("""
                SELECT i.id, i.customer_id, i.contract_id, i.contract_number, i.order_id, i.order_number, i.name,
                       i.milestone, i.status, i.amount, %s AS outstanding, i.due_date,
                       GREATEST(COALESCE(%s, 0), 0) AS days_overdue,
                       (i.milestone = 'BEFORE_DELIVERY' AND i.reached_at IS NOT NULL) AS blocks_handover,
                       COALESCE(i.last_modified_at, i.created_at) AS modified_at
                  FROM payment.installment i
                 WHERE %s
                 ORDER BY %s, i.id
                 LIMIT :limit OFFSET :offset""".formatted(OWED, AGE, where, orderBy(pageable.getSort())), params,
                ITEM);
        return new OpenItems(PageResponse.of(rows, pageable.getPageNumber(), pageable.getPageSize(), totals.items()),
                totals);
    }

    @Override
    @Transactional(readOnly = true)
    public MoneyCount unmatchedTransfers() {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount), 0) AS amount, COUNT(*) AS n
                  FROM payment.bank_transaction
                 WHERE direction = 'IN' AND status IN ('RECEIVED', 'NEEDS_REVIEW')""", new MapSqlParameterSource(),
                (rs, n) -> new MoneyCount(rs.getBigDecimal("amount"), rs.getLong("n")));
    }

    @Override
    @Transactional(readOnly = true)
    public List<DayTotal> receivedByDay(LocalDate from, LocalDate to, UUID customerIdOrNull) {
        MapSqlParameterSource params = new MapSqlParameterSource("from", Objects.requireNonNull(from, "from"))
                .addValue("to", Objects.requireNonNull(to, "to"));
        String customer = "";
        if (customerIdOrNull != null) {
            customer = "AND customer_id = :customer";
            params.addValue("customer", customerIdOrNull);
        }
        // P8 (TT-17): an offset receipt brought no money in; "tiền đã thu trong kỳ" counts bank money only.
        return jdbc.query("""
                SELECT received_on, SUM(amount) AS amount, COUNT(*) AS n
                  FROM payment.payment_receipt
                 WHERE status = 'RECORDED' AND currency = 'VND' AND kind = 'BANK'
                   AND received_on BETWEEN CAST(:from AS date) AND CAST(:to AS date) %s
                 GROUP BY received_on
                 ORDER BY received_on""".formatted(customer), params,
                (rs, n) -> new DayTotal(rs.getObject("received_on", LocalDate.class), rs.getBigDecimal("amount"),
                        rs.getLong("n")));
    }

    @Override
    @Transactional(readOnly = true)
    public MoneyCount raised(LocalDate from, LocalDate to) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(i.amount), 0) AS amount, COUNT(*) AS n
                  FROM payment.installment i
                 WHERE i.currency = 'VND'
                   AND CAST(i.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh' AS date)
                       BETWEEN CAST(:from AS date) AND CAST(:to AS date)""",
                new MapSqlParameterSource("from", Objects.requireNonNull(from, "from"))
                        .addValue("to", Objects.requireNonNull(to, "to")),
                (rs, n) -> new MoneyCount(rs.getBigDecimal("amount"), rs.getLong("n")));
    }

    @Override
    @Transactional(readOnly = true)
    public List<ContractStanding> contracts(Collection<UUID> contractIds, LocalDate today) {
        if (contractIds == null || contractIds.isEmpty()) {
            return List.of();
        }
        MapSqlParameterSource params = params(today).addValue("ids", new ArrayList<>(contractIds));
        return jdbc.query("""
                SELECT i.contract_id,
                       SUM(i.amount) AS value,
                       SUM(i.paid_amount) AS paid,
                       COALESCE(SUM(%1$s) FILTER (WHERE i.status NOT IN ('PAID', 'CANCELLED') AND %1$s > 0), 0)
                           AS owed,
                       COALESCE(SUM(%1$s) FILTER (WHERE i.status NOT IN ('PAID', 'CANCELLED') AND %1$s > 0
                           AND payment.installment_is_overdue(i.due_date, i.status, CAST(:today AS date))), 0)
                           AS overdue
                  FROM payment.installment i
                 WHERE i.contract_id IN (:ids)
                   AND i.milestone IN ('ON_SIGNING', 'BEFORE_DELIVERY', 'AFTER_DELIVERY')
                 GROUP BY i.contract_id""".formatted(OWED), params, (rs, n) -> {
                    BigDecimal value = rs.getBigDecimal("value");
                    BigDecimal paid = rs.getBigDecimal("paid");
                    BigDecimal owed = rs.getBigDecimal("owed");
                    return new ContractStanding(rs.getObject("contract_id", UUID.class), value, paid, owed,
                            rs.getBigDecimal("overdue"), value.subtract(paid).subtract(owed));
                });
    }

    private static MapSqlParameterSource params(LocalDate today) {
        return new MapSqlParameterSource("today", Objects.requireNonNull(today, "today"));
    }

    private static String where(InstallmentSet set, UUID customer, UUID contract, MapSqlParameterSource params) {
        StringBuilder where = new StringBuilder(condition(Objects.requireNonNull(set, "set")));
        if (customer != null) {
            where.append(" AND i.customer_id = :customer");
            params.addValue("customer", customer);
        }
        if (contract != null) {
            where.append(" AND i.contract_id = :contract");
            params.addValue("contract", contract);
        }
        return where.toString();
    }

    /** The whitelisted sort as SQL: the parsed properties only, mapped to fixed column text. */
    private static String orderBy(Sort sort) {
        List<String> parts = new ArrayList<>();
        for (Sort.Order order : sort) {
            String column = SORT_COLUMNS.get(order.getProperty());
            if (column != null) {
                parts.add(column + (order.isAscending() ? " ASC" : " DESC") + " NULLS LAST");
            }
        }
        if (parts.isEmpty()) {
            parts.add(SORT_COLUMNS.get(AuditableEntity.UPDATED_SORT) + " DESC");
        }
        return String.join(", ", parts);
    }
}
