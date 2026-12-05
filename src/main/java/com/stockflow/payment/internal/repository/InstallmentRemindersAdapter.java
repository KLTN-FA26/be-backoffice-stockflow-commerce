package com.stockflow.payment.internal.repository;

import com.stockflow.common.id.Identifiers;
import com.stockflow.payment.internal.domain.InstallmentReminderRule;
import com.stockflow.payment.internal.domain.InstallmentReminders;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Claims and events share a transaction so a rollback never consumes a reminder. */
@Repository
class InstallmentRemindersAdapter implements InstallmentReminders {
    private final NamedParameterJdbcTemplate jdbc;

    InstallmentRemindersAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Candidate> candidates(LocalDate today) {
        return jdbc.query("""
                SELECT i.id, i.remind_from FROM payment.installment i
                 WHERE i.reached_at IS NOT NULL AND i.status IN ('DUE', 'PARTIALLY_PAID')
                   AND i.amount - i.reduced_amount - i.paid_amount > 0
                   AND (CAST(:today AS date) - coalesce(i.due_date, i.remind_from)) IN (-3, 0, 1, 2, 3, 7, 8, 9)
                 ORDER BY i.id
                """, Map.of("today", today), (rs, n) -> new Candidate(rs.getObject("id", UUID.class),
                rs.getObject("remind_from", LocalDate.class)));
    }

    @Override
    public boolean claim(UUID installmentId, InstallmentReminderRule.Kind kind, LocalDate date) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(date, "date");
        return jdbc.update("""
                INSERT INTO payment.installment_reminder(id, installment_id, kind, due_date)
                VALUES (:id, :installment, :kind, :date)
                ON CONFLICT (installment_id, kind, due_date) DO NOTHING
                """, Map.of("id", Identifiers.newId(), "installment", installmentId, "kind", kind.name(),
                "date", date)) == 1;
    }
}
