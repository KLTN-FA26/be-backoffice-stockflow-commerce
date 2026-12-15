package com.stockflow.payment.internal.repository;

import com.stockflow.payment.api.InstallmentsBeforeDelivery;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The payment module's answer to {@link InstallmentsBeforeDelivery}: one statement over its own installments. */
@Component
class InstallmentsBeforeDeliveryAdapter implements InstallmentsBeforeDelivery {

    private final NamedParameterJdbcTemplate jdbc;

    InstallmentsBeforeDeliveryAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Due> of(UUID orderId) {
        if (orderId == null) {
            return List.of();
        }
        return jdbc.query("""
                SELECT i.delivery_batch_id, i.milestone, i.status, i.due_date, i.paid_at
                  FROM payment.installment i
                 WHERE i.order_id = :order
                   AND i.milestone IN ('ON_SIGNING', 'BEFORE_DELIVERY')
                   AND i.status <> 'CANCELLED'
                 ORDER BY i.seq""", Map.of("order", orderId), (rs, n) -> {
                    Timestamp paidAt = rs.getTimestamp("paid_at");
                    return new Due(rs.getObject("delivery_batch_id", UUID.class), rs.getString("milestone"),
                            rs.getString("status"), rs.getObject("due_date", LocalDate.class),
                            paidAt == null ? null : paidAt.toInstant());
                });
    }
}
