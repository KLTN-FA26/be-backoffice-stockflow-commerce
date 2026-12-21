package com.stockflow.order;

import com.stockflow.common.id.Identifiers;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.domain.PricingRequestStatus;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.PricingRequests;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The pricing request persisted (V20270421000210, 000300), through its repository and the {@link PricingRequests} fixture every later lane builds on: what the aggregates do is what the triggers
 * accept, and what the database refuses on its own is refused.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class PricingRequestPersistenceIntegrationTest {

    @Autowired PricingRequestRepository requests;
    @Autowired SkuCostSheetJpaRepository sheets;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager em;

    private PricingRequests fixture;
    private String skuA;
    private String skuB;

    @BeforeEach
    void setUp() {
        fixture = new PricingRequests(requests, sheets, tx, jdbc, em);
        skuA = CustomerSkuRows.issue(jdbc, tx, em, DemoData.CUSTOMER_ID, 50).sku();
        skuB = CustomerSkuRows.issue(jdbc, tx, em, DemoData.CUSTOMER_ID, 50).sku();
    }

    @Test
    @DisplayName("confirmed, confirmed feasible and costed: each step stored and read back as the aggregate left it")
    void theFixtureWalksTheWholeWay() {
        PricingRequest costed = fixture.costedForSkus(DemoData.CUSTOMER_ID, skuA, skuB);

        PricingRequest read = requests.findById(costed.id()).orElseThrow();
        assertThat(read.status()).isEqualTo(PricingRequestStatus.COSTED);
        assertThat(read.requestNumber()).matches("YCG-\\d{8}-\\d{4,}");
        assertThat(read.lines()).extracting(l -> l.sku()).containsExactlyInAnyOrder(skuA, skuB);
        assertThat(read.lines()).allSatisfy(l -> assertThat(l.batchCartons()).containsExactly(PricingRequests.CARTONS));
        assertThat(read.feasibilityConfirmedAt()).isNotNull();
        assertThat(read.feasibilityConfirmedBy()).isEqualTo(costed.feasibilityConfirmedBy()).isNotNull();
        assertThat(read.feasibilityNote()).isNull();
        assertThat(read.fingerprint()).isEqualTo(costed.fingerprint()).hasSize(64);
        assertThat(read.costedBy()).isNotNull();
        assertThat(read.address()).isEqualTo(PricingRequests.address());
        assertThat(read.version()).isEqualTo(costed.version());

        assertThat(sheets.findActiveOfRequest(costed.id())).hasSize(2).allSatisfy(sheet -> {
            assertThat(sheet.getBreaks()).hasSize(1);
        });
        // A request's sheets are not the SKU's sheets in force: the SKU-level readers do not see them.
        assertThat(sheets.findActiveIdsAndSkus()).noneMatch(row -> skuA.equals(row[1]));
    }

    @Test
    @DisplayName("the costs of one SKU in two requests live side by side, one in force per request (D3, D4: the "
            + "SKU-level sheet of before is gone)")
    void requestSheetsSitSideBySide() {
        UUID skuSheet = CostSheetRows.requestSheet(jdbc, tx, em, skuA);
        PricingRequest costed = fixture.costedForSkus(DemoData.CUSTOMER_ID, skuA);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ? AND status = 'ACTIVE'",
                Integer.class, skuA)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.sku_cost_sheet WHERE id = ?", String.class,
                skuSheet)).isEqualTo("ACTIVE");
        assertThat(costed.status()).isEqualTo(PricingRequestStatus.COSTED);
    }

    @Test
    @DisplayName("a costed request locked, quoted and given back by a quote cancelled unsent")
    void lockedAndQuoted() {
        PricingRequest costed = fixture.costedForSkus(DemoData.CUSTOMER_ID, skuA);

        tx.executeWithoutResult(s -> {
            PricingRequest locked = requests.findForUpdate(costed.id()).orElseThrow();
            locked.quoted(Instant.now());
            requests.save(locked);
        });
        assertThat(requests.findById(costed.id()).orElseThrow().status()).isEqualTo(PricingRequestStatus.QUOTED);

        tx.executeWithoutResult(s -> {
            PricingRequest locked = requests.findForUpdate(costed.id()).orElseThrow();
            locked.quoteWithdrawnUnsent();
            requests.save(locked);
        });
        PricingRequest back = requests.findById(costed.id()).orElseThrow();
        assertThat(back.status()).isEqualTo(PricingRequestStatus.COSTED);
        assertThat(back.quotedAt()).isNull();
    }

    @Test
    @DisplayName("a revision supersedes its request and keeps the number, one live revision per root")
    void aRevisionIsStored() {
        PricingRequest confirmed = fixture.confirmed(DemoData.CUSTOMER_ID, skuA);

        PricingRequest revision = tx.execute(s -> {
            PricingRequest locked = requests.findForUpdate(confirmed.id()).orElseThrow();
            PricingRequest next = locked.revise(Identifiers.newId(), new PricingRequest.Draft(DemoData.CUSTOMER_ID,
                    locked.projectId(), locked.source(), null, null, null, null, 1, null, List.of(), locked.address(), "12 thung",
                    locked.lines().stream().map(l -> new PricingRequest.LineDraft(Identifiers.newId(),
                            l.customerSkuId(), l.sku(), l.designSnapshotId(), null, l.uomConversionId(),
                            l.unitsPerCarton(), 12, List.of(12), null)).toList(), locked.confirmedBy()),
                    "khach doi so thung", false,
                    com.stockflow.common.domain.BusinessHours.standard(), 8, Instant.now());
            requests.save(next);
            requests.save(locked);
            return next;
        });

        assertThat(requests.findById(confirmed.id()).orElseThrow().status())
                .isEqualTo(PricingRequestStatus.SUPERSEDED);
        PricingRequest read = requests.findById(revision.id()).orElseThrow();
        assertThat(read.revisionNo()).isEqualTo(2);
        assertThat(read.requestNumber()).isEqualTo(confirmed.requestNumber());
        assertThat(read.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(12));
    }

    @Test
    @DisplayName("the coordinator's note is stored as written, once: confirmation, note and fingerprint never change "
            + "afterwards (ck_pricing_request_feasibility, tg_pricing_request_frozen)")
    void theFeasibilityConfirmationIsStoredOnce() {
        PricingRequest confirmed = fixture.confirmed(DemoData.CUSTOMER_ID, skuA);
        UUID coordinator = tx.execute(s -> ReferenceRows.user(em));
        tx.executeWithoutResult(s -> {
            PricingRequest locked = requests.findForUpdate(confirmed.id()).orElseThrow();
            locked.confirmFeasibility("Xuong kip giao dot 1", List.of(), coordinator,
                    com.stockflow.common.domain.BusinessHours.standard(), 8, Instant.now());
            requests.save(locked);
        });

        PricingRequest read = requests.findById(confirmed.id()).orElseThrow();
        assertThat(read.status()).isEqualTo(PricingRequestStatus.AWAITING_COST);
        assertThat(read.feasibilityConfirmedBy()).isEqualTo(coordinator);
        assertThat(read.feasibilityNote()).isEqualTo("Xuong kip giao dot 1");
        assertThat(read.fingerprint()).hasSize(64);
        assertThat(read.costDueAt()).isNotNull();

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.pricing_request SET feasibility_note = 'khac' WHERE id = ?", confirmed.id())))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.pricing_request SET feasibility_confirmed_at = NULL, feasibility_confirmed_by = NULL "
                        + "WHERE id = ?", confirmed.id())))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    @DisplayName("the database refuses what no aggregate does: a frozen parameter changed, a second cost of a SKU")
    void theDatabaseRefusesOnItsOwn() {
        PricingRequest costed = fixture.costedForSkus(DemoData.CUSTOMER_ID, skuA);
        UUID accountant = tx.execute(s -> ReferenceRows.user(em));

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.pricing_request SET batch_count = 2 WHERE id = ?", costed.id())))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("batch_count never changes");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.pricing_request SET status = 'AWAITING_ROUTE' WHERE id = ?", costed.id())))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("COSTED");
        // Checked at commit: the second sheet in force of the SKU in the request.
        assertThatThrownBy(() -> CostSheetRows.coverRequest(jdbc, tx, costed.id(), skuA, 1_500, accountant))
                .hasRootCauseInstanceOf(java.sql.SQLException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "DELETE FROM ordering.pricing_request_line WHERE pricing_request_id = ?", costed.id())))
                .isInstanceOf(DataAccessException.class);
    }
}
