package com.stockflow.order;

import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The plate-set list filtered by customer (SOAT-CODE-2 #10, second half): the customer's SKU codes are one read bounded
 * by that customer ({@code product :: api CustomerSkus.codesOf}), not every SKU's owner, and the page is read in a fixed
 * number of statements whatever the number of sets - with the D3 base of each PARTIAL set on it.
 *
 * <p>Statements are counted the way the jpa-orm-review skill measures them: Hibernate's prepared statements plus every
 * call on the spied {@code JdbcTemplate} ({@code PlateUsageQuery} reads through it, which Hibernate does not see). The
 * annotations are {@code MoveBinSuggestionIntegrationTest}'s, so both share one context.</p>
 */
@SecuredIntegrationTest
class PlateSetListIntegrationTest {

    @MockitoBean JwtDecoder decoder;
    @MockitoSpyBean JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired PlateSetService plateSets;

    /**
     * A customer with {@code skus} SKUs, each printing with a set not made, and half of them revisions printing with a
     * PARTIAL set on the first SKU's set (made a month ago): the sets of one customer, PARTIAL ones included.
     */
    private UUID customerWith(int skus) {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID warehouse = jdbc.queryForObject("SELECT id FROM warehouse.warehouse WHERE prefix = 'DNI'", UUID.class);
        CustomerSkuRows.Issued first = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
        UUID base = tx.execute(s -> PlateSetRows.notMade(jdbc, first.id()));
        tx.executeWithoutResult(s -> PlateSetRows.made(jdbc, base, warehouse, LocalDate.now().minusMonths(1)));
        for (int i = 1; i < skus; i++) {
            CustomerSkuRows.Issued next = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
            boolean revision = i % 2 == 1;
            tx.executeWithoutResult(s -> {
                if (revision) {
                    PlateSetRows.partial(jdbc, next.id(), base);
                } else {
                    PlateSetRows.notMade(jdbc, next.id());
                }
            });
        }
        return customer;
    }

    private long statements(UUID customer, List<PlateSetService.PlateSetView> seen) {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        Mockito.clearInvocations(jdbc);
        try {
            seen.addAll(plateSets.list(new PlateSetService.Filter(null, null, null, null, customer), 0, 50).items());
            return statistics.getPrepareStatementCount() + Mockito.mockingDetails(jdbc).getInvocations().size();
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }

    @Test
    @DisplayName("SOAT-CODE-2 #10: the list by customer shows only that customer's sets, in as many statements for 3 sets "
            + "as for 9")
    void customerFilterIsBounded() {
        UUID few = customerWith(3);
        UUID many = customerWith(9);
        statements(few, new ArrayList<>());   // warm: limits and settings read once per method

        List<PlateSetService.PlateSetView> fewSets = new ArrayList<>();
        List<PlateSetService.PlateSetView> manySets = new ArrayList<>();
        long small = statements(few, fewSets);
        long large = statements(many, manySets);

        assertThat(fewSets).as("each SKU's live set").filteredOn(set -> set.retired() == null).hasSize(3);
        assertThat(manySets).filteredOn(set -> set.retired() == null).hasSize(9);
        List<String> codes = jdbc.queryForList("SELECT sku FROM product.customer_skus WHERE customer_id = ?",
                String.class, few);
        assertThat(fewSets).allSatisfy(set -> assertThat(set.skus()).allSatisfy(s ->
                assertThat(codes).contains(s.sku())));
        assertThat(manySets).filteredOn(set -> set.base() != null).isNotEmpty()
                .allSatisfy(set -> assertThat(set.base().missing()).isFalse());
        assertThat(large).as("statements for %s sets against %s", manySets.size(), fewSets.size()).isEqualTo(small);
    }
}
