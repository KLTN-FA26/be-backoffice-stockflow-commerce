package com.stockflow.payment.internal.repository;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.payment.api.CustomerInstallments;
import com.stockflow.payment.internal.domain.InstallmentBook;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The payment module's answer to {@link CustomerInstallments}: one statement over its own instalments. Overdue is worked
 * out here from the due date and today's business date, as everywhere since V20261121000100: it is never stored.
 */
@Component
class CustomerInstallmentsAdapter implements CustomerInstallments {

    private static final int MAX_LIMIT = 50;

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    private final InstallmentBook book;

    CustomerInstallmentsAdapter(NamedParameterJdbcTemplate jdbc, Clock clock, InstallmentBook book) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.book = book;
    }

    /** Read through the installment itself, so the reference and what is owed are the ones its own rules give. */
    @Override
    @Transactional(readOnly = true)
    public Optional<Transfer> transfer(UUID installmentId) {
        if (installmentId == null) {
            return Optional.empty();
        }
        LocalDate today = BusinessCalendar.date(clock.instant());
        return book.find(installmentId).map(i -> new Transfer(i.id(), i.customerId(), i.contractId(),
                i.contractNumber(), i.orderId(), i.orderNumber(), i.seq(), i.name(), i.amount(), i.outstanding(),
                i.currency(), i.dueDate(), i.status().name(), i.overdue(today), i.transferReference()));
    }

    @Override
    @Transactional(readOnly = true)
    public Map<Integer, PlanDue> planDues(UUID contractId) {
        if (contractId == null) {
            return Map.of();
        }
        LocalDate today = BusinessCalendar.date(clock.instant());
        Map<Integer, PlanDue> dues = new java.util.TreeMap<>();
        jdbc.query("""
                SELECT i.seq, i.due_date,
                       payment.installment_is_overdue(i.due_date, i.status::text, :today) AS overdue
                  FROM payment.installment i
                 WHERE i.contract_id = :contract AND i.contract_installment_id IS NOT NULL""",
                Map.of("contract", contractId, "today", today), rs -> {
                    LocalDate dueDate = rs.getObject("due_date", LocalDate.class);
                    int seq = rs.getInt("seq");
                    dues.put(seq, new PlanDue(seq, dueDate, rs.getBoolean("overdue")
                            ? (int) java.time.temporal.ChronoUnit.DAYS.between(dueDate, today) : 0));
                });
        return dues;
    }

    @Override
    @Transactional(readOnly = true)
    public Receivable standing(UUID customerId) {
        if (customerId == null) {
            return new Receivable(BigDecimal.ZERO, BigDecimal.ZERO, "VND", 0);
        }
        LocalDate today = BusinessCalendar.date(clock.instant());
        return jdbc.queryForObject("""
                SELECT coalesce(sum(i.amount - i.paid_amount - i.reduced_amount), 0) AS outstanding,
                       coalesce(sum(i.amount - i.paid_amount - i.reduced_amount)
                                FILTER (WHERE i.due_date < :today), 0) AS overdue,
                       coalesce(min(i.currency), 'VND') AS currency, count(*) AS open_count
                  FROM payment.installment i
                 WHERE i.customer_id = :customer AND i.status IN ('NOT_DUE', 'DUE', 'PARTIALLY_PAID')""",
                Map.of("customer", customerId, "today", today),
                (rs, n) -> new Receivable(rs.getBigDecimal("outstanding"), rs.getBigDecimal("overdue"),
                        rs.getString("currency"), rs.getInt("open_count")));
    }

    @Override
    @Transactional(readOnly = true)
    public List<OpenInstallment> openOf(UUID customerId, int limit) {
        if (customerId == null) {
            return List.of();
        }
        LocalDate today = BusinessCalendar.date(clock.instant());
        return jdbc.query("""
                SELECT i.id, i.contract_id, i.contract_number, i.order_id, i.order_number, i.seq, i.name, i.amount,
                       i.paid_amount, i.reduced_amount, i.currency, i.due_date, i.status
                  FROM payment.installment i
                 WHERE i.customer_id = :customer AND i.status IN ('NOT_DUE', 'DUE', 'PARTIALLY_PAID')
                 ORDER BY i.due_date ASC NULLS LAST, i.contract_number, i.seq
                 LIMIT :limit""", Map.of("customer", customerId, "limit", Math.max(1, Math.min(limit, MAX_LIMIT))),
                (rs, n) -> {
                    LocalDate dueDate = rs.getObject("due_date", LocalDate.class);
                    BigDecimal amount = rs.getBigDecimal("amount");
                    BigDecimal paid = rs.getBigDecimal("paid_amount");
                    BigDecimal reduced = rs.getBigDecimal("reduced_amount");
                    return new OpenInstallment(rs.getObject("id", UUID.class), rs.getObject("contract_id", UUID.class),
                            rs.getString("contract_number"), rs.getObject("order_id", UUID.class),
                            rs.getString("order_number"), rs.getInt("seq"), rs.getString("name"),
                            amount, paid, rs.getString("currency"), dueDate, rs.getString("status"),
                            dueDate != null && dueDate.isBefore(today), reduced,
                            // Installment.outstanding(): none of these is CANCELLED, so it is the plain difference.
                            amount.subtract(paid).subtract(reduced));
                });
    }
}
