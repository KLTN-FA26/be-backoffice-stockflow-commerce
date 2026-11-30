package com.stockflow.order;

import com.stockflow.inventory.api.InventoryService;
import com.stockflow.order.internal.domain.DeliveryBatchRecords;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.support.SecuredIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review N-4: the bulk reads behind {@code GET /api/v1/production-progress} ({@code DeliveryBatchService.schedules})
 * take every in-progress order, and every hold of them, at once. PostgreSQL's JDBC driver refuses a statement with
 * more than 65,535 bind parameters ("PreparedStatement can have at most 65,535 parameters"), which an
 * {@code IN (:ids)} of one parameter per id reaches; each read is asked here, against the real database, with more ids
 * than that. None names a row, so each must answer nothing - and not fail.
 *
 * <p>The count has to be past the real limit: at 40,000 ids (the first version of this test, written against a
 * believed limit of 32,767) every read passed with or without chunking, so it proved nothing (review R2-2).
 * {@link InventoryService#holds} asks two queries, the carton allocations ({@code findHolds}) and the SKU holds
 * ({@code findSoft}); both are JPQL and both must be chunked.</p>
 *
 * <p>{@link SecuredIntegrationTest} with its decoder mock only to share the secured tests' application context.</p>
 */
@SecuredIntegrationTest
class BulkReadsBeyondTheBindLimitIntegrationTest {

    /** More than the driver's 65,535 parameters in one statement. */
    private static final int BEYOND_THE_LIMIT = 70_000;

    @MockitoBean JwtDecoder decoder;
    @Autowired OrderRepository orders;
    @Autowired SalesContractRepository contracts;
    @Autowired DeliveryBatchRecords records;
    @Autowired InventoryService inventory;
    @Autowired TransactionTemplate tx;

    @Test
    @DisplayName("N-4: orders, live contracts, batch holds, releases, window moves and holds each answer for 70,000 ids")
    void everyBulkReadTakesMoreIdsThanOneStatementMayBind() {
        List<UUID> ids = Stream.generate(UUID::randomUUID).limit(BEYOND_THE_LIMIT).toList();

        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            assertThat(orders.findAllForReading(ids)).as("orders: JPQL, chunked").isEmpty();
            assertThat(contracts.findLiveByOrderIds(ids)).as("live contracts: JPQL, chunked").isEmpty();
            assertThat(records.holdsOfOrders(ids)).as("batch holds: one uuid[] parameter").isEmpty();
            assertThat(records.releasesOfOrders(ids)).as("releases: one uuid[] parameter").isEmpty();
            assertThat(records.windowChangesOfOrders(ids)).as("window moves: one uuid[] parameter").isEmpty();
            assertThat(inventory.holds(ids)).as("holds: allocations and SKU holds (findSoft), JPQL, chunked").isEmpty();
        });
    }
}
