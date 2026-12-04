package com.stockflow.product;

import com.stockflow.common.security.DataScope;
import com.stockflow.product.api.ListProductsQuery;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.internal.service.ProductTaxonomyService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.SqlLog;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestUsers;
import com.stockflow.support.UpdatedOrderProbe;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * GET /products: the order touched last first, as before - now through the same default every list has (SORT-COL-0303),
 * which orders a never-modified product by its creation instead of putting it first (a bare nullable column sorts NULL as
 * the largest value). The client's sort - {@code lastModifiedAt} among them - wins.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class ProductListDefaultOrderIntegrationTest {

    @Autowired ProductService products;
    @Autowired ProductTaxonomyService taxonomy;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private static void asAdmin(Runnable call) {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, call);
    }

    @Test
    @DisplayName("no sort: changed last first, ties by id; name asked for: by name")
    void productList() {
        SqlLog.assertUpdatedFirst("product.products", () -> asAdmin(() -> products.list(new ListProductsQuery(0, 20,
                null, null, null, null, null))));
        SqlLog.assertOrder("product.products", () -> asAdmin(() -> products.list(new ListProductsQuery(0, 20, null, null,
                null, null, "name,asc"))), SqlLog.ascendingBy("name"));
        SqlLog.assertOrder("product.products", () -> asAdmin(() -> products.list(new ListProductsQuery(0, 20, null, null,
                null, null, "lastModifiedAt,desc"))), SqlLog.UPDATED_DESC);
    }

    @Test
    @DisplayName("products: the one changed last first, a never-modified one by its creation, a tie by id; a sort asked "
            + "for wins")
    void productListOrder() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(tx.execute(s -> ReferenceRows.product(entityManager)).productId());
        }
        var five = UpdatedOrderProbe.arrange(jdbc, tx, "product.products", ids);
        // Every page: the five come last when the list is read oldest first.
        java.util.function.Function<String, List<UUID>> listed = sort -> {
            List<UUID> found = new ArrayList<>();
            for (int page = 0; ; page++) {
                final int number = page;
                var items = WithCurrentUser.call(TestUsers.admin(), DataScope.ALL, () -> products.list(
                        new ListProductsQuery(number, 200, null, null, null, null, sort))).items();
                if (items.isEmpty()) {
                    return found;
                }
                items.forEach(row -> found.add(row.productId()));
            }
        };

        UpdatedOrderProbe.assertDefault(five, listed.apply(null));
        UpdatedOrderProbe.assertDefault(five, listed.apply("lastModifiedAt,desc"));
        UpdatedOrderProbe.assertAscending(five, listed.apply("lastModifiedAt,asc"));
        five.restore();
    }

    @Test
    @DisplayName("GET /brands (a catalog, SORT-DM-0303): changed last first; a picker asks for name,asc")
    void brandList() {
        SqlLog.assertUpdatedFirst("product.brands", () -> asAdmin(() -> taxonomy.brands(null, null, 0, 20, null)));
        SqlLog.assertOrder("product.brands", () -> asAdmin(() -> taxonomy.brands(null, null, 0, 20, "name,asc")),
                SqlLog.ascendingBy("name"));
    }
}
