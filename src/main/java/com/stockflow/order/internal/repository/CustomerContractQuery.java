package com.stockflow.order.internal.repository;

import com.stockflow.common.api.PageResponse;
import com.stockflow.order.internal.domain.CustomerContractRow;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One row query joins only ordering tables; no aggregate restoration or per-contract lookup is needed.
 * A separate count preserves totals even on an out-of-range page. Initial drafts and cancelled contracts are
 * absent exactly as in the per-order customer GET; a reopened draft is visible under its portal status.
 */
@Repository
public class CustomerContractQuery {

    private static final String PORTAL_STATUS = "CASE WHEN c.status = 'DRAFT' THEN 'CHANGES_REQUESTED' ELSE c.status END";
    private static final String FROM = """
             FROM ordering.sales_contract c
             JOIN ordering.customer_order o ON o.id = c.order_id
            WHERE o.customer_id = :customerId
              AND c.status <> 'CANCELLED'
              AND (c.status <> 'DRAFT' OR c.revision > 1)
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public CustomerContractQuery(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public PageResponse<CustomerContractRow> list(UUID customerId, Pageable page, List<String> statuses, String search) {
        var parameters = new MapSqlParameterSource("customerId", customerId)
                .addValue("limit", page.getPageSize()).addValue("offset", page.getOffset());
        String where = FROM;
        if (!statuses.isEmpty()) {
            where += " AND (" + PORTAL_STATUS + ") IN (:statuses)";
            parameters.addValue("statuses", statuses);
        }
        if (search != null && !search.isBlank()) {
            // Literal substring search: wildcard characters in a contract number must not broaden the filter.
            where += " AND (c.contract_number ILIKE :search ESCAPE '!' OR o.order_number ILIKE :search ESCAPE '!')";
            parameters.addValue("search", "%" + search.replace("!", "!!").replace("%", "!%")
                    .replace("_", "!_") + "%");
        }
        Long total = jdbc.queryForObject("SELECT count(*)" + where, parameters, Long.class);
        List<CustomerContractRow> rows = jdbc.query("SELECT c.id, c.contract_number, " + PORTAL_STATUS + " AS portal_status, "
                        + "o.id AS order_id, o.order_number, c.sent_at, c.signed_at, o.total_amount" + where
                        + " ORDER BY c.created_at DESC, c.id DESC LIMIT :limit OFFSET :offset", parameters,
                (rs, n) -> new CustomerContractRow(rs.getObject("id", UUID.class), rs.getString("contract_number"),
                        rs.getString("portal_status"), rs.getObject("order_id", UUID.class),
                        rs.getString("order_number"), instant(rs.getTimestamp("sent_at")),
                        instant(rs.getTimestamp("signed_at")), rs.getBigDecimal("total_amount"), 0, 0, null, null));
        return PageResponse.of(rows, page.getPageNumber(), page.getPageSize(), total == null ? 0 : total);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
