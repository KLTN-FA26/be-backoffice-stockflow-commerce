package com.stockflow.order;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.CostSheetPublished;
import com.stockflow.contracts.DesignProjectQuoteRequested;
import com.stockflow.contracts.DesignReviewed;
import com.stockflow.design.spi.PlateSets;
import com.stockflow.order.internal.domain.MarginPair;
import com.stockflow.order.internal.service.MarginPolicyService;
import com.stockflow.support.Await;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.RevisionSkus;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A revision approved with "reuse the older SKU's plates" (ADR-0021; KE-HOACH 3.2c T2; BR-Q37; B2.8): with the older
 * SKU's sheet in force, its figures are copied to the new SKU in the approval's transaction - usable at once, so the
 * customer's quote request opens no pricing request for it, the Accountant is told, and the older sheet's own band is
 * not copied. With the older sheet expired, or none, nothing is copied and the pricing request opens as usual. The
 * approval's transaction is played as the design module runs it: the plate choice through {@code design :: spi
 * PlateSets} and {@code DesignReviewed} published in it.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@RecordApplicationEvents
class ParentCostSheetCopierIntegrationTest {

    private static final Duration ASYNC = Duration.ofSeconds(20);

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEvents events;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired PlateSets plateSets;
    @Autowired MarginPolicyService marginPolicies;

    private UUID accountant;
    private UUID manager;
    private UUID coordinator;
    private UUID account;
    private UUID customer;
    private LocalDate today;
    private Instant started;

    @BeforeEach
    void setUp() {
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        accountant = staff.staff("ACCOUNTANT");
        manager = staff.staff("SALES_MANAGER");
        coordinator = staff.staff("PRODUCTION_COORDINATOR");
        account = staff.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        today = LocalDate.now(BusinessCalendar.ZONE);
        started = Instant.now();
    }

    @Test
    @DisplayName("Ink-only revision reusing the plates, older sheet in force: copied in the approval, same figures and "
            + "last day, no band, usable at once - no pricing request opens; the Accountant is told. An expired older "
            + "sheet copies nothing and the request opens")
    void copiedAtTheApprovalOnlyFromASheetInForce() {
        CustomerSkuRows.Issued parent = parentWithKeptPlates();
        UUID parentSheet = CostSheetRows.sheet(jdbc, tx, parent.sku(), accountant, today.minusDays(10),
                today.plusDays(12), new long[][] {{1, 1500}, {100, 1300}});
        marginPolicies.putOverride(parentSheet, new MarginPolicyService.PutOverrideCommand(null,
                new BigDecimal("12"), new BigDecimal("35"), Map.of(100, MarginPair.of("8", "25")), "khách lớn",
                null), manager);
        CustomerSkuRows.Issued revision = RevisionSkus.revise(jdbc, tx, entityManager, customer, parent, 2);

        CustomerSkuRows.Issued expiredParent = parentWithKeptPlates();
        CostSheetRows.sheet(jdbc, tx, expiredParent.sku(), accountant, today.minusDays(40), today.minusDays(1),
                new long[][] {{1, 1400}});
        CustomerSkuRows.Issued uncovered = RevisionSkus.revise(jdbc, tx, entityManager, customer, expiredParent, 2);

        UUID request = quoteRequest(Map.of(designOf(revision), 10, designOf(uncovered), 10));
        UUID set = approveReusingPlates(revision, parent);
        UUID otherSet = approveReusingPlates(uncovered, expiredParent);

        Map<String, Object> copy = jdbc.queryForMap("""
                SELECT id, status, origin, source_sheet_id, copied_for_plate_set_id, entered_by, valid_from,
                       valid_until FROM ordering.sku_cost_sheet WHERE sku = ?""", revision.sku());
        UUID copyId = (UUID) copy.get("id");
        assertThat(copy).containsEntry("status", "ACTIVE").containsEntry("origin", "COPIED_FROM_PARENT")
                .containsEntry("source_sheet_id", parentSheet).containsEntry("copied_for_plate_set_id", set)
                .containsEntry("entered_by", null);
        assertThat(copy.get("valid_from").toString()).isEqualTo(today.toString());
        assertThat(copy.get("valid_until").toString()).as("the older sheet's last day")
                .isEqualTo(today.plusDays(12).toString());
        assertThat(jdbc.queryForList("SELECT min_cartons || '@' || unit_cost FROM ordering.sku_cost_break "
                + "WHERE cost_sheet_id = ? ORDER BY min_cartons", String.class, copyId))
                .containsExactly("1@1500", "100@1300");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_margin_override WHERE cost_sheet_id = ?",
                Long.class, copyId)).as("the older sheet's band is not copied").isZero();
        assertThat(jdbc.queryForObject("SELECT ordering.cost_sheet_valid(?, ?)", Boolean.class, copyId, today))
                .as("usable at once").isTrue();
        assertThat(jdbc.queryForList("SELECT action, changed_by FROM ordering.sku_cost_sheet_change "
                + "WHERE cost_sheet_id = ?", copyId)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("action", "COPIED_FROM_PARENT").containsEntry("changed_by", null));
        assertThat(events.stream(CostSheetPublished.class).filter(e -> e.costSheetId().equals(copyId)))
                .singleElement().satisfies(e -> {
                    assertThat(e.origin()).isEqualTo("COPIED_FROM_PARENT");
                    assertThat(e.sourceSku()).isEqualTo(parent.sku());
                    assertThat(e.enteredBy()).isNull();
                    assertThat(e.previousOverride()).isFalse();
                });
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.sku_cost_sheet WHERE id = ?", String.class,
                parentSheet)).as("the older SKU keeps its sheet").isEqualTo("ACTIVE");

        assertThat(otherSet).isNotNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ?", Long.class,
                uncovered.sku())).as("an expired older sheet is not copied").isZero();

        requested(request);
        Await.until("the pricing requests followed", ASYNC, this::eventsDone);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.cost_request WHERE sku = ?", Long.class,
                revision.sku())).as("priced by the copy: nothing to ask").isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.cost_request WHERE sku = ?", String.class,
                uncovered.sku())).as("the normal path").isEqualTo("OPEN");
        Await.until("the Accountant is told of the copy", ASYNC, () -> new StaffFixtures(jdbc, tx, entityManager)
                .titles(accountant).stream().anyMatch(t -> t.contains(revision.sku()) && t.contains(parent.sku())));
    }

    @Test
    @DisplayName("Nothing is copied when the older SKU has no sheet, when the choice is not reuse, or when the new SKU "
            + "already has a sheet of its own")
    void nothingCopiedOtherwise() {
        CustomerSkuRows.Issued bare = parentWithKeptPlates();
        CustomerSkuRows.Issued ofBare = RevisionSkus.revise(jdbc, tx, entityManager, customer, bare, 2);
        approveReusingPlates(ofBare, bare);
        assertThat(sheetsOf(ofBare.sku())).isZero();

        CustomerSkuRows.Issued parent = parentWithKeptPlates();
        CostSheetRows.sheet(jdbc, tx, parent.sku(), accountant, today, today.plusDays(9), new long[][] {{1, 900}});
        CustomerSkuRows.Issued fresh = RevisionSkus.revise(jdbc, tx, entityManager, customer, parent, 2);
        tx.executeWithoutResult(s -> plateSets.record(new PlateSets.RecordPlates(fresh.id(), fresh.sku(),
                fresh.snapshotId(), "FLEXO", 2, parent.snapshotId(), PlateSets.Choice.NEW, new BigDecimal("900000"),
                null, coordinator)));
        assertThat(sheetsOf(fresh.sku())).as("new plates: the Accountant prices it").isZero();

        CustomerSkuRows.Issued priced = RevisionSkus.revise(jdbc, tx, entityManager, customer, parent, 2);
        UUID own = CostSheetRows.sheet(jdbc, tx, priced.sku(), accountant, today, today.plusDays(30),
                new long[][] {{1, 777}});
        approveReusingPlates(priced, parent);
        assertThat(jdbc.queryForList("SELECT id FROM ordering.sku_cost_sheet WHERE sku = ?", UUID.class,
                priced.sku())).as("the Accountant's figure is kept").containsExactly(own);
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    /** A SKU with an approved design whose plates are kept (FLEXO, not made yet): what a revision may reuse. */
    private CustomerSkuRows.Issued parentWithKeptPlates() {
        CustomerSkuRows.Issued parent = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        tx.executeWithoutResult(s -> PlateSetRows.notMade(jdbc, parent.id()));
        return parent;
    }

    /** The approval's transaction: the plate choice REUSE_PARENT written, DesignReviewed published. */
    private UUID approveReusingPlates(CustomerSkuRows.Issued revision, CustomerSkuRows.Issued parent) {
        return tx.execute(s -> {
            UUID set = plateSets.record(new PlateSets.RecordPlates(revision.id(), revision.sku(),
                    revision.snapshotId(), "FLEXO", 2, parent.snapshotId(), PlateSets.Choice.REUSE_PARENT, null, null,
                    coordinator));
            publisher.publishEvent(new DesignReviewed(designOf(revision), account, "APPROVED", revision.sku(),
                    Instant.now()));
            return set;
        });
    }

    private UUID designOf(CustomerSkuRows.Issued issued) {
        return CustomerSkuRows.designOf(jdbc, issued);
    }

    private UUID quoteRequest(Map<UUID, Integer> cartons) {
        UUID project = Identifiers.newId();
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                    VALUES (?, ?, ?, 'Bo nhan dien quan', 'ACTIVE', NOW())""", project, customer, account);
            cartons.keySet().forEach(design -> jdbc.update("UPDATE design.design_draft SET project_id = ? WHERE id = ?",
                    project, design));
            jdbc.update("""
                    INSERT INTO design.design_project_quote_request (id, project_id, requested_by,
                        desired_delivery_date, status, created_at)
                    VALUES (?, ?, ?, ?, 'OPEN', NOW())""", id, project, account, today.plusDays(30));
            cartons.forEach((design, n) -> jdbc.update("INSERT INTO design.design_project_quote_request_line"
                    + " (request_id, draft_id, cartons) VALUES (?, ?, ?)", id, design, n));
        });
        return id;
    }

    private void requested(UUID request) {
        UUID project = jdbc.queryForObject("SELECT project_id FROM design.design_project_quote_request WHERE id = ?",
                UUID.class, request);
        List<DesignProjectQuoteRequested.Line> lines = jdbc.query("""
                SELECT l.draft_id, l.cartons FROM design.design_project_quote_request_line l WHERE l.request_id = ?""",
                (rs, i) -> new DesignProjectQuoteRequested.Line(rs.getObject(1, UUID.class), null, rs.getInt(2)),
                request);
        tx.executeWithoutResult(s -> publisher.publishEvent(new DesignProjectQuoteRequested(request, project, customer,
                lines, today.plusDays(30), Instant.now())));
    }

    private boolean eventsDone() {
        Long waiting = jdbc.queryForObject("SELECT count(*) FROM event_publication WHERE completion_date IS NULL "
                + "AND listener_id LIKE ? AND publication_date >= ?", Long.class, "%CostRequestSourcesListener%",
                Timestamp.from(started));
        return waiting != null && waiting == 0;
    }

    private long sheetsOf(String sku) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ?", Long.class, sku);
        return n == null ? 0 : n;
    }
}
