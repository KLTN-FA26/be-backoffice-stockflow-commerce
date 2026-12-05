package com.stockflow.order.internal.repository;

import com.stockflow.order.api.SignedContracts;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link SignedContracts} over {@code ordering.sales_contract} and {@code ordering.customer_order}, the module's own
 * schema. A contract is signed once the company signed too ({@code ck_sales_contract_signed}: {@code signed_on} is
 * set exactly then), so the period reads {@code signed_on}.
 */
@Component
class SignedContractsAdapter implements SignedContracts {

    private final NamedParameterJdbcTemplate jdbc;

    SignedContractsAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public List<SignedContract> signedBetween(LocalDate from, LocalDate to, UUID customerIdOrNull) {
        MapSqlParameterSource params = new MapSqlParameterSource("from", Objects.requireNonNull(from, "from"))
                .addValue("to", Objects.requireNonNull(to, "to"));
        String customer = "";
        if (customerIdOrNull != null) {
            customer = "AND o.customer_id = :customer";
            params.addValue("customer", customerIdOrNull);
        }
        return jdbc.query("""
                SELECT c.id, c.contract_number, c.order_id, o.order_number, o.customer_id, c.signed_on, c.status
                  FROM ordering.sales_contract c
                  JOIN ordering.customer_order o ON o.id = c.order_id
                 WHERE c.signed_on BETWEEN CAST(:from AS date) AND CAST(:to AS date) %s
                 ORDER BY c.signed_on DESC, c.contract_number DESC""".formatted(customer), params,
                (rs, n) -> new SignedContract(rs.getObject("id", UUID.class), rs.getString("contract_number"),
                        rs.getObject("order_id", UUID.class), rs.getString("order_number"),
                        rs.getObject("customer_id", UUID.class), rs.getObject("signed_on", LocalDate.class),
                        rs.getString("status")));
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, OrderRef> orders(Collection<UUID> orderIds) {
        Map<UUID, OrderRef> found = new LinkedHashMap<>();
        if (orderIds == null || orderIds.isEmpty()) {
            return found;
        }
        jdbc.query("SELECT id, order_number, customer_id FROM ordering.customer_order WHERE id IN (:ids)",
                new MapSqlParameterSource("ids", new ArrayList<>(orderIds)),
                (java.sql.ResultSet rs) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    found.put(id, new OrderRef(id, rs.getString("order_number"),
                            rs.getObject("customer_id", UUID.class)));
                });
        return found;
    }
}
