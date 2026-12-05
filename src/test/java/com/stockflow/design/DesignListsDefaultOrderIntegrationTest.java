package com.stockflow.design;

import com.stockflow.common.security.DataScope;
import com.stockflow.design.internal.domain.ReviewRoundStatus;
import com.stockflow.design.internal.service.DesignProjectQuoteRequestService;
import com.stockflow.design.internal.service.DesignProjectService;
import com.stockflow.design.internal.service.DesignReviewRoundService;
import com.stockflow.design.internal.service.DesignReviewService;
import com.stockflow.design.internal.service.DesignWorkflowService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RowClones;
import com.stockflow.support.UpdatedOrderProbe;
import com.stockflow.support.SqlLog;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Owner decision SORT-COL-0303 for the design lists: designs, projects and project quote requests come by the one changed
 * last, and so do the coordinator's two review queues - designs awaiting review and review rounds - which used to put the
 * longest waiting first (SORT-FIFO-0303). The {@code ORDER BY} each sends to the database is read ({@link SqlLog}). The
 * customer's own design list already had this order ({@code CustomerDesignsAdapter}); a design's decisions and a project's
 * history are timelines and keep theirs.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class DesignListsDefaultOrderIntegrationTest {

    private static final Pattern UPDATED_JPQL = Pattern.compile(
            "coalesce\\(\\w+\\.last_modified_at, ?\\w+\\.created_at\\) desc, ?\\w+\\.id desc");

    @Autowired DesignWorkflowService designs;
    @Autowired DesignProjectService projects;
    @Autowired DesignProjectQuoteRequestService quoteRequests;
    @Autowired DesignReviewService reviewQueue;
    @Autowired DesignReviewRoundService reviewRounds;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    private static void asAdmin(Runnable call) {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, call);
    }

    @Test
    @DisplayName("GET /designs, /design-projects, /design-project-quote-requests: changed last first")
    void lists() {
        UUID someone = UUID.randomUUID();
        SqlLog.assertUpdatedFirst("design.design_draft", () -> asAdmin(() -> designs.list(someone, null, null,
                PageRequest.of(0, 20))));
        SqlLog.assertOrder("design.design_project", () -> asAdmin(() -> projects.list(someone, null,
                PageRequest.of(0, 20))), UPDATED_JPQL);
        SqlLog.assertUpdatedFirst("design.design_project_quote_request", () -> asAdmin(() -> quoteRequests.list(null,
                null, null, null, PageRequest.of(0, 20))));
    }

    @Test
    @DisplayName("the review queue and the queue of rounds: changed last first, no longer the longest waiting")
    void reviewQueues() {
        SqlLog.assertOrder("design.design_draft", () -> asAdmin(() -> reviewQueue.queue(PageRequest.of(0, 20))),
                UPDATED_JPQL);
        // Every status of the filter - all, waiting, decided - reads through the one query, in the same order.
        for (var status : java.util.Arrays.asList(null, ReviewRoundStatus.WAITING, ReviewRoundStatus.DECIDED)) {
            SqlLog.assertOrder("design.design_review_round",
                    () -> asAdmin(() -> reviewRounds.queue(status, PageRequest.of(0, 20))), UPDATED_JPQL);
        }
    }

    @Test
    @DisplayName("a user's designs: the one changed last first, a never-modified one by its creation, a tie by id")
    void designOrder() {
        var template = jdbc.queryForMap("SELECT id, owner_user_id FROM design.design_draft WHERE status IN "
                + "('DRAFT', 'PENDING_REVIEW', 'APPROVED') ORDER BY id LIMIT 1");
        UUID owner = (UUID) template.get("owner_user_id");
        var ids = RowClones.five(jdbc, tx, "design.design_draft", (UUID) template.get("id"),
                "current_artifact_id");
        var five = UpdatedOrderProbe.arrange(jdbc, tx, "design.design_draft", ids);
        try {
            List<UUID> listed = WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> designs.list(owner, null,
                    null, PageRequest.of(0, 50))).getContent().stream()
                    .map(com.stockflow.design.internal.service.DesignWorkflowService.DraftView::id).toList();
            UpdatedOrderProbe.assertDefault(five, listed);
        } finally {
            RowClones.delete(jdbc, tx, "design.design_draft", ids);
        }
    }
}
