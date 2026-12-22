package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.WarehousePrints;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * "Khuôn lưu đến dd/mm/yyyy" for the storefront (B3.4; LUONG-NGHIEP-VU 4.4, 6): the customer reads the last day the
 * plates of their own SKU are kept - a day, never a cost, a keeper or an internal state; another customer's SKU is
 * 404 as one that does not exist; plates made for every run, not made, retired or extended are answered as the flow
 * shows them; staff are refused.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class CustomerPlateKeepIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired PlateSetService plateSets;

    private SecuredMvc http;
    private StaffFixtures staff;
    private UUID coordinator;
    private UUID account;
    private UUID customer;
    private int idleMonths;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        staff = new StaffFixtures(jdbc, tx, entityManager);
        coordinator = staff.staff("PRODUCTION_COORDINATOR");
        account = staff.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        idleMonths = jdbc.queryForObject("SELECT plate_idle_months FROM product.print_methods WHERE code = 'FLEXO'",
                Integer.class);
    }

    @Test
    @DisplayName("My SKU with kept plates: the day only, no cost, keeper or state; a day already past is shown as it "
            + "is; an extension moves it")
    void keptPlatesShowTheDayOnly() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        UUID set = tx.execute(s -> PlateSetRows.notMade(jdbc, sku));
        LocalDate madeOn = LocalDate.now().minusMonths(2);
        made(set, madeOn);

        JsonNode answer = mapper.readTree(http.asCustomer(account, get(path(sku)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(answer.at("/data/sku").asText()).isEqualTo(sku);
        assertThat(LocalDate.parse(answer.at("/data/keepUntil").asText())).isEqualTo(madeOn.plusMonths(idleMonths));
        List<String> fields = new ArrayList<>();
        answer.at("/data").fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("sku", "keepUntil");
        String body = answer.toString();
        assertThat(body).doesNotContain("1500000").doesNotContain("cost").doesNotContain("holder")
                .doesNotContain(set.toString()).doesNotContain("IN_USE").doesNotContain("expired");

        LocalDate extended = madeOn.plusMonths(idleMonths).plusDays(60);
        plateSets.extend(set, version(set), extended, null, "còn tốt", coordinator);
        http.asCustomer(account, get(path(sku))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.keepUntil").value(extended.toString()));

        String old = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        UUID oldSet = tx.execute(s -> PlateSetRows.notMade(jdbc, old));
        LocalDate longAgo = LocalDate.now().minusMonths(idleMonths).minusDays(20);
        made(oldSet, longAgo);
        http.asCustomer(account, get(path(old))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.keepUntil").value(longAgo.plusMonths(idleMonths).toString()));
    }

    @Test
    @DisplayName("Decision of 19/12: kept at two warehouses, the day is the one the back office shows - the set the SKU "
            + "prints with - never the latest of the two")
    void twoWarehousesShowTheDayTheBackOfficeShows() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        UUID first = tx.execute(s -> PlateSetRows.notMade(jdbc, sku));
        LocalDate madeOn = LocalDate.now().minusMonths(2);
        made(first, madeOn);
        UUID other = com.stockflow.support.DemoData.WAREHOUSE_HCM;
        tx.executeWithoutResult(s -> PlateSetRows.keptAt(jdbc, sku, other, LocalDate.now()));

        LocalDate expected = madeOn.plusMonths(idleMonths);
        assertThat(plateSets.keptUntil(List.of(sku))).containsEntry(sku, expected);
        http.asCustomer(account, get(path(sku))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.keepUntil").value(expected.toString()));
    }

    @Test
    @DisplayName("No day to show: plates made for every run, plates not made yet, a retired set - 204")
    void noDayToShow() throws Exception {
        // An issued SKU carries kept plates, made (CustomerSkuRows.issue): replaced by plates made for every run.
        CustomerSkuRows.Issued perRunSku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10);
        String perRun = perRunSku.sku();
        tx.executeWithoutResult(s -> PlateSetRows.perRun(jdbc, perRunSku.id()));
        http.asCustomer(account, get(path(perRun))).andExpect(status().isNoContent());

        String notMade = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        tx.executeWithoutResult(s -> PlateSetRows.notMade(jdbc, notMade));
        http.asCustomer(account, get(path(notMade))).andExpect(status().isNoContent());

        String retired = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        UUID set = tx.execute(s -> PlateSetRows.notMade(jdbc, retired));
        made(set, LocalDate.now().minusMonths(1));
        plateSets.retire(set, version(set), com.stockflow.order.internal.domain.PlateRetiredKind.WORN, "mòn",
                coordinator);
        http.asCustomer(account, get(path(retired))).andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("Another customer's SKU and a SKU that does not exist: 404 alike; staff: 403; nobody signed in: 401")
    void onlyMine() throws Exception {
        UUID other = tx.execute(s -> ReferenceRows.customer(entityManager));
        String theirs = CustomerSkuRows.issue(jdbc, tx, entityManager, other, 10).sku();
        UUID theirSet = tx.execute(s -> PlateSetRows.notMade(jdbc, theirs));
        made(theirSet, LocalDate.now().minusMonths(1));

        http.asCustomer(account, get(path(theirs))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_SKU_NOT_FOUND"));
        http.asCustomer(account, get(path("NO-SUCH-SKU-" + UUID.randomUUID()))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_SKU_NOT_FOUND"));
        http.asRole(Role.SALES_STAFF, staff.staff("SALES_STAFF"), get(path(theirs)))
                .andExpect(status().isForbidden());
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(path(theirs))).andExpect(status().isForbidden());
        http.asRole(Role.SYSTEM_ADMIN, staff.staff("SYSTEM_ADMIN"), get(path(theirs)))
                .andExpect(status().isForbidden());
        http.anonymous(get(path(theirs))).andExpect(status().isUnauthorized());
    }

    private static String path(String sku) {
        return "/api/v1/customer-skus/me/" + sku + "/plate-keep";
    }

    /** Made at a demo warehouse on {@code madeOn}, as the first production order going into production makes it. */
    private void made(UUID set, LocalDate madeOn) {
        UUID warehouse = jdbc.queryForObject("SELECT id FROM warehouse.warehouse WHERE prefix = 'DNI'", UUID.class);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by,
                                                           changed_at)
                    VALUES (gen_random_uuid(), ?, 'MADE', ?, ?, NOW())""", set, WarehousePrints.workshopOf(jdbc, warehouse), coordinator);
            jdbc.update("UPDATE ordering.plate_set SET status = 'IN_USE', holder_workshop_id = ?, made_on = ? "
                    + "WHERE id = ?", WarehousePrints.workshopOf(jdbc, warehouse), madeOn, set);
        });
    }

    private long version(UUID set) {
        return jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, set);
    }
}
