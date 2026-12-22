package com.stockflow.order;

import com.stockflow.common.security.Role;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.PresigningStorage;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.SecuredMvc;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A production order's sending and acceptance over HTTP, with security on: this is where the real filter chain and the
 * permission aspect run. No route of a production order's files opens without a token.
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import({PostgresContainer.class, RedisContainer.class, PresigningStorage.Config.class})
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class ProductionOrderDispatchSecurityIntegrationTest extends ProductionOrderDispatchFixtures {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;

    @Test
    @DisplayName("2026-12-22: the slip needs a token, and so does every route that once opened by a signed link")
    void noFileOpensWithoutAToken() throws Exception {
        ProductionOrder sent = sent();

        mvc.perform(get("/api/v1/production-orders/" + sent.id() + "/slip")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/production-order-files/" + sent.id() + "/slip").param("expires", "1")
                .param("signature", "x")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("2026-11-20: the coordinator sends a draft over HTTP; the approval, submission and return routes are "
            + "gone (404), and a Sales Manager cannot send (403)")
    void theCoordinatorSendsAndTheApprovalRoutesAreGone() throws Exception {
        SecuredMvc http = new SecuredMvc(mvc, decoder);
        ProductionOrder draft = drafted();
        String base = "/api/v1/production-orders/" + draft.id();
        String version = "{\"version\": " + draft.version() + "}";
        java.util.UUID manager = tx.execute(s -> com.stockflow.support.ReferenceRows.user(entityManager));

        for (String gone : new String[] {"/approval", "/submission", "/return"}) {
            http.asRole(Role.SALES_MANAGER, manager, post(base + gone).contentType(MediaType.APPLICATION_JSON)
                            .content(version))
                    .andExpect(status().isNotFound());
            http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, post(base + gone)
                            .contentType(MediaType.APPLICATION_JSON).content(version))
                    .andExpect(status().isNotFound());
        }
        http.asRole(Role.SALES_MANAGER, manager, post(base + "/sending").contentType(MediaType.APPLICATION_JSON)
                        .content(version))
                .andExpect(status().isForbidden());
        assertThat(reread(draft.id()).status().name()).as("nothing moved yet").isEqualTo("DRAFT");

        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, post(base + "/sending")
                        .contentType(MediaType.APPLICATION_JSON).content(version))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SENT"))
                .andExpect(jsonPath("$.data.sentBy").value(coordinator.toString()))
                .andExpect(jsonPath("$.data.drawnUpBy").value(coordinator.toString()))
                .andExpect(jsonPath("$.data.approvedBy").doesNotExist());
    }

    @Test
    @DisplayName("17 §4.3 step 8: the acceptance note is stored with the acceptance and returned with the order")
    void theAcceptanceNoteIsReturnedWithTheOrder() throws Exception {
        SecuredMvc http = new SecuredMvc(mvc, decoder);
        ProductionOrder sent = sent();
        String base = "/api/v1/production-orders/" + sent.id();
        String day = java.time.LocalDate.now().plusDays(10).toString();

        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, post(base + "/acceptance")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + sent.version() + ", \"expectedCompletionDate\": \"" + day
                                + "\", \"note\": \"  anh Hung, Zalo  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.data.acceptanceNote").value("anh Hung, Zalo"));
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(base))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.acceptanceNote").value("anh Hung, Zalo"));
    }

    @Test
    @DisplayName("an acceptance note over 500 characters is 400, nothing accepted")
    void anOverlongAcceptanceNoteIsRefused() throws Exception {
        SecuredMvc http = new SecuredMvc(mvc, decoder);
        ProductionOrder sent = sent();
        String day = java.time.LocalDate.now().plusDays(10).toString();

        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, post("/api/v1/production-orders/" + sent.id()
                        + "/acceptance").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\": " + sent.version() + ", \"expectedCompletionDate\": \"" + day
                                + "\", \"note\": \"" + "x".repeat(501) + "\"}"))
                .andExpect(status().isBadRequest());
        assertThat(reread(sent.id()).status().name()).isEqualTo("SENT");
    }

    @Test
    @DisplayName("2026-12-22: over HTTP the coordinator sees the workshops, draws up for one of two, and finds it by "
            + "workshop; an edit names another")
    void theCoordinatorChoosesTheWorkshop() throws Exception {
        SecuredMvc http = new SecuredMvc(mvc, decoder);
        Warehouse place = warehouse();
        java.util.UUID other = tx.execute(s -> com.stockflow.support.WarehousePrints.another(jdbc, place.id(),
                "Xưởng 2", "SCREEN"));
        java.util.UUID orderId = confirmedOrder(place);
        java.util.UUID line = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?",
                java.util.UUID.class, orderId);
        String base = "/api/v1/production-orders";

        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(base + "/workshop-options")
                        .param("salesOrderId", orderId.toString()).param("batchSeq", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].lines[0].lackingCartons").value(12))
                .andExpect(jsonPath("$.data[0].lines[0].printable").value(true));
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(base + "/workshop-options")
                .param("salesOrderId", orderId.toString())).andExpect(status().isBadRequest());
        http.asRole(Role.WAREHOUSE_MANAGER, warehouseManager, get(base + "/workshop-options")
                .param("salesOrderId", orderId.toString()).param("batchSeq", "1")).andExpect(status().isForbidden());

        String bare = "{\"salesOrderId\":\"" + orderId + "\",\"deliveryBatchSeq\":1";
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, post(base).contentType(MediaType.APPLICATION_JSON)
                        .content(bare + "}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("WORKSHOP_CHOICE_REQUIRED"));
        String twice = "{\"orderLineId\":\"" + line + "\",\"cartons\":5}";
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, post(base).contentType(MediaType.APPLICATION_JSON)
                        .content(bare + ",\"workshopId\":\"" + other + "\",\"lines\":[" + twice + "," + twice + "]}"))
                .andExpect(status().isBadRequest());
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, post(base).contentType(MediaType.APPLICATION_JSON)
                        .content(bare + ",\"workshopId\":\"" + other + "\",\"lines\":[" + twice + "]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.workshopId").value(other.toString()))
                .andExpect(jsonPath("$.data.workshopName").value("Xưởng 2"))
                .andExpect(jsonPath("$.data.lines[0].cartons").value(5));
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(base).param("workshopId", other.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(1));
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(base).param("workshopId",
                        com.stockflow.support.WarehousePrints.workshopOf(jdbc, place.id()).toString()))
                .andExpect(jsonPath("$.data.items.length()").value(0));
        http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, post(base + "/make-ups")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cardId\":\"" + java.util.UUID.randomUUID()
                                + "\"}")).andExpect(status().isNotFound());
    }
}
