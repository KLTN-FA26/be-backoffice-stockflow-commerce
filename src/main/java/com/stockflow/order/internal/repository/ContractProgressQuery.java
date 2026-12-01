package com.stockflow.order.internal.repository;

import com.stockflow.order.api.ContractProgress;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link ContractProgress#of} in one statement over this module's own tables: the live contract's row and the outcome of
 * its latest credit review, read as columns rather than by loading the aggregate, whose restore reads the payment plan,
 * the batches and the revisions the answer does not need.
 *
 * <p>"Latest" is the newest submission ({@code submitted_at}, then the UUIDv7 id for two in the same instant): a
 * contract refused, changed and sent again has several rows, and only the last says where it stands.</p>
 */
@Repository
public class ContractProgressQuery {

    private static final String SQL = """
            SELECT k.status, k.credit_review, k.terms_review, k.sign_by,
                   (SELECT r.outcome
                      FROM ordering.contract_credit_review r
                     WHERE r.contract_id = k.id
                     ORDER BY r.submitted_at DESC, r.id DESC
                     LIMIT 1) AS latest_credit_review
              FROM ordering.sales_contract k
             WHERE k.order_id = :orderId AND k.status <> 'CANCELLED'""";

    private final NamedParameterJdbcTemplate jdbc;

    public ContractProgressQuery(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The order's live contract ({@code uk_sales_contract_order_live}: at most one row); empty when there is none. */
    public Optional<ContractProgress.Progress> of(UUID orderId) {
        return jdbc.query(SQL, new MapSqlParameterSource("orderId", orderId),
                (rs, n) -> new ContractProgress.Progress(rs.getString("status"),
                        "PENDING".equals(rs.getString("credit_review")), rs.getString("latest_credit_review"),
                        rs.getString("terms_review"), rs.getObject("sign_by", LocalDate.class)))
                .stream().findFirst();
    }
}
