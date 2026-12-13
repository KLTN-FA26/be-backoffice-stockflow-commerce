package com.stockflow.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.stockflow.design.internal.service.DesignSalesReviewService;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Sales' step for a test whose subject comes after it (design-3d-print plan §11): a submitted design waits for Sales,
 * and the coordinator sees it only once Sales forward it. Forwarded through the service as the demo seed's Sales Manager
 * - who acts for every customer - so the step is the real one, its checks included, not rows written by hand.
 */
public final class SalesForwarding {

    private SalesForwarding() {
    }

    /** The demo seed's first active Sales Manager. */
    public static UUID manager(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT " + ApprovedPrint.SALES_MANAGER, UUID.class);
    }

    /** Every design of {@code round} still waiting for Sales, forwarded at its current version; each must go. */
    public static void forwardAll(DesignSalesReviewService sales, JdbcTemplate jdbc, Object round) {
        List<DesignSalesReviewService.DesignAtVersion> waiting = jdbc.query("SELECT d.id, d.version FROM "
                + "design.design_review_round_design rd JOIN design.design_draft d ON d.id = rd.draft_id "
                + "WHERE rd.round_id = ?::uuid AND rd.sales_outcome IS NULL AND rd.outcome IS NULL ORDER BY d.id",
                (row, i) -> new DesignSalesReviewService.DesignAtVersion(row.getObject(1, UUID.class), row.getLong(2)),
                round.toString());
        assertThat(waiting).as("designs of round %s waiting for Sales", round).isNotEmpty();
        assertThat(sales.forward(UUID.fromString(round.toString()), manager(jdbc), waiting))
                .extracting(DesignSalesReviewService.ForwardOutcome::outcome).containsOnly("FORWARDED");
    }

    /** The open round {@code design} waits in. */
    public static UUID roundOf(JdbcTemplate jdbc, Object design) {
        return jdbc.queryForObject("SELECT round_id FROM design.design_review_round_design WHERE draft_id = ?::uuid "
                + "AND outcome IS NULL", UUID.class, design.toString());
    }

    /** As {@link #forwardAll}, for the round {@code design} waits in. */
    public static void forwardRoundOf(DesignSalesReviewService sales, JdbcTemplate jdbc, Object design) {
        forwardAll(sales, jdbc, roundOf(jdbc, design));
    }
}
