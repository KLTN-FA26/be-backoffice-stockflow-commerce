package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The plate price list over HTTP with security on (owner decision 23/12/2026): the Sales Manager creates, changes and
 * removes a price, a stale version and another role are refused, and every write leaves its row in the history. On
 * DRY_OFFSET, whose demo price is put back after each test: the database is shared with the other test classes.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false"})
class PlatePriceListIntegrationTest {

    private static final String PRICES = "/api/v1/plate-prices";
    private static final String METHOD = "DRY_OFFSET";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private SecuredMvc http;
    private UUID manager;
    private UUID other;
    private UUID cups;
    private BigDecimal seeded;

    @BeforeEach
    void setUp() throws Exception {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        manager = staff.staff("SALES_MANAGER");
        other = staff.staff("SALES_STAFF");
        cups = jdbc.queryForObject("SELECT id FROM product.print_product_types WHERE code = 'CUP_PP'", UUID.class);
        seeded = method(list()).at("/general/unitPrice").decimalValue();
        removeAll();
    }

    @AfterEach
    void putBack() throws Exception {
        removeAll();
        save(null, seeded.longValueExact(), null).andExpect(status().isOk());
    }

    private void removeAll() throws Exception {
        JsonNode method = method(list());
        if (method.at("/general").isObject()) {   // a null field is left out of the answer
            remove(method.at("/general")).andExpect(status().isOk());
        }
        for (JsonNode row : method.at("/byProductType")) {
            remove(row).andExpect(status().isOk());
        }
    }

    private ResultActions as(Role role, UUID user, MockHttpServletRequestBuilder request, Object body) throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        }
        return http.asRole(role, user, request);
    }

    private JsonNode data(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private JsonNode list() throws Exception {
        return data(as(Role.SALES_MANAGER, manager, get(PRICES), null).andExpect(status().isOk()));
    }

    private static JsonNode method(JsonNode list) {
        for (JsonNode method : list.at("/methods")) {
            if (METHOD.equals(method.at("/code").asText())) {
                return method;
            }
        }
        throw new AssertionError("no " + METHOD + " in " + list);
    }

    private static Map<String, Object> price(UUID type, long unitPrice, Long version) {
        Map<String, Object> body = new HashMap<>();
        body.put("methodCode", METHOD);
        body.put("productTypeId", type);
        body.put("unitPrice", unitPrice);
        body.put("version", version);
        body.put("note", "báo giá xưởng");
        return body;
    }

    private ResultActions save(UUID type, long unitPrice, Long version) throws Exception {
        return as(Role.SALES_MANAGER, manager, put(PRICES), price(type, unitPrice, version));
    }

    private ResultActions remove(JsonNode row) throws Exception {
        return as(Role.SALES_MANAGER, manager, delete(PRICES + "/" + row.at("/id").asText()).param("version",
                row.at("/version").asText()), null);
    }

    @Test
    @DisplayName("Created, changed, removed: each answer is the whole list, and the history keeps who, before and after")
    void createChangeRemove() throws Exception {
        assertThat(method(list()).at("/general").isMissingNode()).as("no price").isTrue();

        JsonNode created = method(data(save(null, 450000, null).andExpect(status().isOk())));
        assertThat(created.at("/general/unitPrice").asLong()).isEqualTo(450000);
        assertThat(created.at("/general/updatedByName").asText()).isNotBlank();
        JsonNode typed = method(data(save(cups, 600000, null).andExpect(status().isOk())));
        assertThat(typed.at("/general/unitPrice").asLong()).as("the other price stands").isEqualTo(450000);
        assertThat(typed.at("/byProductType")).singleElement().satisfies(row -> {
            assertThat(row.at("/productTypeId").asText()).isEqualTo(cups.toString());
            assertThat(row.at("/productTypeName").asText()).isNotBlank();
            assertThat(row.at("/unitPrice").asLong()).isEqualTo(600000);
        });
        long version = created.at("/general/version").asLong();
        JsonNode changed = method(data(save(null, 480000, version).andExpect(status().isOk())));
        assertThat(changed.at("/general/unitPrice").asLong()).isEqualTo(480000);
        assertThat(changed.at("/general/version").asLong()).isGreaterThan(version);
        JsonNode removed = method(data(remove(changed.at("/general")).andExpect(status().isOk())));
        assertThat(removed.at("/general").isMissingNode()).isTrue();
        assertThat(removed.at("/byProductType")).hasSize(1);

        JsonNode history = data(as(Role.SALES_MANAGER, manager, get(PRICES + "/changes").param("size", "4"), null)
                .andExpect(status().isOk())).at("/items");
        assertThat(history).extracting(row -> row.at("/action").asText()).containsExactly("DELETE", "UPDATE", "CREATE",
                "CREATE");
        assertThat(history.get(1).at("/unitPriceBefore").asLong()).isEqualTo(450000);
        assertThat(history.get(1).at("/unitPriceAfter").asLong()).isEqualTo(480000);
        assertThat(history.get(1).at("/note").asText()).isEqualTo("báo giá xưởng");
        assertThat(history.get(1).at("/changedByName").asText()).isNotBlank();
        assertThat(history.get(0).at("/unitPriceAfter").isMissingNode()).isTrue();
        assertThat(history.get(2).at("/productTypeId").asText()).isEqualTo(cups.toString());
        assertThat(history).allSatisfy(row -> assertThat(row.at("/methodCode").asText()).isEqualTo(METHOD));
    }

    @Test
    @DisplayName("A stale version, a price created twice, one removed meanwhile: 409, and the price stands")
    void stale() throws Exception {
        JsonNode created = method(data(save(null, 450000, null).andExpect(status().isOk()))).at("/general");
        long version = created.at("/version").asLong();
        save(null, 470000, version).andExpect(status().isOk());
        for (Long sent : new Long[] {version, null}) {
            save(null, 490000, sent).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        }
        remove(created).andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        assertThat(method(list()).at("/general/unitPrice").asLong()).isEqualTo(470000);
        remove(method(list()).at("/general")).andExpect(status().isOk());
        remove(created).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PLATE_PRICE_NOT_FOUND"));
    }

    @Test
    @DisplayName("Sales Staff, the coordinator and the accountant read the list; only the Sales Manager and the system "
            + "admin write it")
    void whoMay() throws Exception {
        save(null, 450000, null).andExpect(status().isOk());
        String id = method(list()).at("/general/id").asText();
        for (Role reader : List.of(Role.SALES_STAFF, Role.PRODUCTION_COORDINATOR, Role.ACCOUNTANT)) {
            as(reader, other, get(PRICES), null).andExpect(status().isOk());
            as(reader, other, get(PRICES + "/changes"), null).andExpect(status().isOk());
            as(reader, other, put(PRICES), price(null, 1, 0L)).andExpect(status().isForbidden());
            as(reader, other, delete(PRICES + "/" + id).param("version", "0"), null).andExpect(status().isForbidden());
        }
        as(Role.WAREHOUSE_STAFF, other, get(PRICES), null).andExpect(status().isForbidden());
        as(Role.CUSTOMER, other, get(PRICES), null).andExpect(status().isForbidden());
        assertThat(method(list()).at("/general/unitPrice").asLong()).isEqualTo(450000);
    }

    @Test
    @DisplayName("0 is no price, and a method or a product type that does not exist has none")
    void refused() throws Exception {
        save(null, 0, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PLATE_PRICE_INVALID"));
        save(UUID.randomUUID(), 450000, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PRINT_PRODUCT_TYPE_NOT_FOUND"));
        Map<String, Object> unknown = price(null, 450000, null);
        unknown.put("methodCode", "NO_SUCH_METHOD");
        as(Role.SALES_MANAGER, manager, put(PRICES), unknown).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PRINT_METHOD_NOT_FOUND"));
    }
}
