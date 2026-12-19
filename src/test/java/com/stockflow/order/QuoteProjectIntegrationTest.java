package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.design.internal.service.DesignProjectService;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A quote is drawn up for one design project (flow audit 2026-12-03 §2, V20270301000100): drawn up only for a project
 * of its customer, its lines only SKUs of designs in that project, listed by project or as legacy, and a design a quote
 * in progress names stays in its project (§2.4, decision Q10). Through the real services and the database's triggers.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class QuoteProjectIntegrationTest {

    @Autowired Quotes quotes;
    @Autowired com.stockflow.support.DrawnQuotes drawnQuotes;
    @Autowired DesignProjectService projects;
    @Autowired com.stockflow.order.internal.service.PricingRequestService requests;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private CurrentUser sales;
    private UUID portalUser;
    private UUID customerId;
    private UUID project;
    private UUID otherProject;
    private String sku;
    private String otherSku;
    private UUID design;

    @BeforeEach
    void aCustomerWithTwoProjects() {
        UUID salesUser = tx.execute(s -> ReferenceRows.user(entityManager));
        sales = new CurrentUser(salesUser, "sales-" + salesUser, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Du an', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "project-" + customerId + "@example.com"));
        CustomerSkuRows.Issued issued = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customerId, 10);
        CustomerSkuRows.Issued other = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customerId, 10);
        sku = issued.sku();
        otherSku = other.sku();
        design = CustomerSkuRows.designOf(jdbc, issued);
        project = ReferenceRows.designProject(jdbc, customerId);
        otherProject = Identifiers.newId();
        UUID otherDesign = CustomerSkuRows.designOf(jdbc, other);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                    VALUES (?, ?, ?, 'Du an thu hai', 'ACTIVE', NOW())""", otherProject, customerId, portalUser);
            jdbc.update("UPDATE design.design_draft SET owner_user_id = ? WHERE id IN (?, ?)", portalUser, design,
                    otherDesign);
            jdbc.update("UPDATE design.design_draft SET project_id = ? WHERE id = ?", otherProject, otherDesign);
        });
    }

    private static Quotes.Draft draft(String... skus) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, java.util.Arrays.stream(skus)
                .map(code -> new Quotes.Line(code, 20, List.of(new Quotes.Tier(2, new BigDecimal("3000"))))).toList());
    }

    /**
     * The quote of {@code draft}, drawn from a costed pricing request (ADR-0022): the request is of the project its
     * first SKU's design is in, and the quote takes its project from it.
     */
    private Quotes.QuoteView create(UUID projectId, Quotes.Draft draft) {
        Quotes.QuoteView drawn = drawnQuotes.create(sales, customerId, draft);
        assertThat(drawn.projectId()).isEqualTo(projectId);
        return drawn;
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    @Test
    @DisplayName("a quote is drawn from a pricing request of a project of its customer, names that project, and keeps "
            + "SKUs of designs in it")
    void aQuoteIsOfOneProjectOfItsCustomer() {
        // A quote is born only from a pricing request (ADR-0022), which is of one project: the refusals of the removed
        // create call (no project, another customer's, a SKU outside it) are the request's to make now.
        Quotes.QuoteView drafted = create(project, draft(sku));
        assertThat(drafted.projectId()).isEqualTo(project);
        assertThat(drafted.projectName()).isEqualTo("Test project");
        assertThat(drafted.noProject()).isFalse();
        // A SKU outside the project cannot be put on it (and its lines are the request's: only the prices change, 6.2).
        assertThat(code(catchThrowable(() -> quotes.edit(sales, drafted.id(), drafted.version(), draft(otherSku)))))
                .isEqualTo(ErrorCode.QUOTE_LINE_OUTSIDE_PROJECT);
        Quotes.QuoteView edited = drawnQuotes.edit(sales, drafted.id(), drafted.version(), draft(sku));
        assertThat(edited.projectId()).isEqualTo(project);

        Quotes.QuoteView elsewhere = create(otherProject, draft(otherSku));
        assertThat(quotes.list(sales, criteria(project, false)).items()).extracting(Quotes.Row::id)
                .containsExactly(drafted.id());
        assertThat(quotes.list(sales, criteria(otherProject, false)).items()).singleElement()
                .satisfies(row -> {
                    assertThat(row.id()).isEqualTo(elsewhere.id());
                    assertThat(row.projectName()).isEqualTo("Du an thu hai");
                    assertThat(row.noProject()).isFalse();
                });
        assertThat(quotes.statusCounts(sales, criteria(project, false)).total()).isEqualTo(1);
        assertThat(quotes.list(sales, criteria(null, true)).items()).isEmpty();
    }

    @Test
    @DisplayName("the database refuses a line of a design in another project even when the service is bypassed")
    void theTriggerRefusesALineOutsideTheProject() {
        Quotes.QuoteView drafted = create(project, draft(sku));
        // The other SKU with its own carton unit: only the project rule is left to refuse it.
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE ordering.quote_line l SET sku = c.sku, uom_conversion_id = c.unit, units_per_carton = c.factor
                  FROM (SELECT cs.sku, u.id AS unit, u.factor FROM product.customer_skus cs
                          JOIN inventory.uom_conversions u ON u.variant_id = cs.variant_id AND u.active AND u.factor > 1
                         WHERE cs.sku = ? ORDER BY u.id LIMIT 1) c
                 WHERE l.quote_id = ?""", otherSku, drafted.id())))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("tg_quote_line_in_project");
    }

    @Test
    @DisplayName("a design a quote in progress names stays in its project until the quote is settled")
    void aDesignOnALiveQuoteIsNotMoved() {
        Quotes.QuoteView drafted = create(project, draft(sku));
        Throwable refused = catchThrowable(() -> projects.addDesign(otherProject, portalUser, design));
        assertThat(code(refused)).isEqualTo(ErrorCode.DESIGN_ON_LIVE_QUOTE);
        assertThat(((BusinessException) refused).details()).containsEntry("projectId", project)
                .containsEntry("quoteNumbers", List.of());   // a draft never sent is not named to the customer
        assertThat(jdbc.queryForObject("SELECT project_id FROM design.design_draft WHERE id = ?", UUID.class, design))
                .isEqualTo(project);

        Quotes.QuoteView cancelled = quotes.cancel(sales, drafted.id(), drafted.version(), "Khong lam nua");
        assertThat(cancelled.status()).isEqualTo(QuoteStatus.CANCELLED);
        // The quote cancelled unsent gives its pricing request back to Sales, COSTED (ADR-0022): the request is still a
        // deal of the project naming the design, until it is cancelled too.
        assertThat(code(catchThrowable(() -> projects.addDesign(otherProject, portalUser, design))))
                .isEqualTo(ErrorCode.DESIGN_ON_LIVE_QUOTE);
        UUID request = cancelled.pricingRequest().id();
        requests.cancel(sales, request, jdbc.queryForObject("SELECT version FROM ordering.pricing_request WHERE id = ?",
                Long.class, request), "Khong lam nua");
        projects.addDesign(otherProject, portalUser, design);
        assertThat(jdbc.queryForObject("SELECT project_id FROM design.design_draft WHERE id = ?", UUID.class, design))
                .isEqualTo(otherProject);
    }

    private Quotes.Criteria criteria(UUID projectId, boolean legacyOnly) {
        return new Quotes.Criteria(customerId, null, null, 0, 20, null, false, null, null, projectId, legacyOnly);
    }
}
