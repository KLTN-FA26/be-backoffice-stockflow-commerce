package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Role;
import com.stockflow.design.api.DesignService;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.order.internal.service.PricingRequestService;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.PricingRequests;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A pricing request over HTTP with security on (quote rework 18/12, HOP-DONG-API §2 - §4): Sales confirm it from a
 * customer's design request, the coordinator confirms the delivery schedule can be met (owner 20/12), the Accountant
 * reads the facts - every active producer printing each line and every active warehouse - and costs it: COSTED; a
 * return from each step, a revision, a cancellation; the costs of an identical earlier request reused at the
 * confirmation; and what each role may not do or read - Sales read no cost and no producer.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class PricingRequestIntegrationTest {

    private static final String REQUESTS = "/api/v1/pricing-requests";

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired PricingRequestRepository pricingRequests;
    @Autowired SkuCostSheetJpaRepository sheets;
    @Autowired PricingRequestService service;
    @MockitoSpyBean DesignService designs;

    private SecuredMvc http;
    private UUID sales;
    private UUID coordinator;
    private UUID accountant;
    private UUID account;
    private UUID customer;
    private UUID address;
    private UUID producer;

    @BeforeEach
    void setUp() {
        http = new SecuredMvc(mvc, decoder);
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        sales = staff.staff("SALES_STAFF");
        coordinator = staff.staff("PRODUCTION_COORDINATOR");
        accountant = staff.staff("ACCOUNTANT");
        account = staff.staff("CUSTOMER");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        address = shippingAddress(customer);
        producer = new PricingRequests(pricingRequests, sheets, tx, jdbc, entityManager).producer();
    }

    @Test
    @DisplayName("from a design request: confirmed (the same key twice, one request), confirmed feasible, costed - "
            + "COSTED; the design request is closed and answered; Sales read no cost and no producer")
    void confirmFeasibilityCost() throws Exception {
        CustomerSkuRows.Issued issued = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID project = ReferenceRows.designProject(jdbc, customer);
        UUID design = CustomerSkuRows.designOf(jdbc, issued);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET project_id = ? WHERE id = ?",
                project, design));
        UUID designRequest = designRequest(project, design, 40);

        JsonNode draft = data(http.asRole(Role.SALES_STAFF, sales, get(REQUESTS + "/prefill")
                .param("quoteRequestId", designRequest.toString())).andExpect(status().isOk()));
        assertThat(draft.path("source").asText()).isEqualTo("QUOTE_REQUEST");
        assertThat(draft.path("lines")).hasSize(1);
        assertThat(draft.path("lines").get(0).path("sku").asText()).isEqualTo(issued.sku());

        UUID key = Identifiers.newId();
        Map<String, Object> body = create(key, "QUOTE_REQUEST", Map.of(issued.sku(), 40));
        body.put("sourceQuoteRequestId", designRequest);
        JsonNode created = data(send(Role.SALES_STAFF, sales, post(REQUESTS), body).andExpect(status().isCreated()));
        UUID id = UUID.fromString(created.path("id").asText());
        assertThat(created.path("status").asText()).isEqualTo("AWAITING_ROUTE");
        assertThat(created.path("requestNumber").asText()).startsWith("YCG-");
        assertThat(data(send(Role.SALES_STAFF, sales, post(REQUESTS), body).andExpect(status().isOk()))
                .path("id").asText()).isEqualTo(id.toString());
        assertThat(jdbc.queryForObject("SELECT status FROM design.design_project_quote_request WHERE id = ?",
                String.class, designRequest)).isEqualTo("CLOSED");

        JsonNode waiting = data(http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(REQUESTS + "/" + id))
                .andExpect(status().isOk()));
        assertThat(waiting.path("actions").toString()).contains("CONFIRM_FEASIBILITY", "RETURN_ROUTING");
        send(Role.PRODUCTION_COORDINATOR, coordinator, post(REQUESTS + "/" + id + "/feasibility-confirmation"),
                Map.of("version", created.path("version").asLong(), "note", "x".repeat(1001)))
                .andExpect(status().isBadRequest());
        JsonNode routed = data(send(Role.PRODUCTION_COORDINATOR, coordinator, post(REQUESTS + "/" + id
                + "/feasibility-confirmation"), Map.of("version", created.path("version").asLong(), "note",
                "Xuong kip lich giao")).andExpect(status().isOk()));
        assertThat(routed.path("status").asText()).isEqualTo("AWAITING_COST");
        assertThat(routed.path("feasibility").path("note").asText()).isEqualTo("Xuong kip lich giao");
        assertThat(routed.path("feasibility").path("confirmedBy").path("id").asText()).isEqualTo(coordinator.toString());
        assertThat(routed.has("route")).as("no route any more").isFalse();
        send(Role.PRODUCTION_COORDINATOR, coordinator, post(REQUESTS + "/" + id + "/feasibility-confirmation"),
                Map.of("version", routed.path("version").asLong())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRICING_REQUEST_STATE_INVALID"));

        JsonNode facts = data(http.asRole(Role.ACCOUNTANT, accountant, get(REQUESTS + "/" + id + "/costing-facts"))
                .andExpect(status().isOk()));
        assertThat(facts.path("copyText").asText()).contains(issued.sku(), "Xuong kip lich giao");
        assertThat(facts.path("feasibilityNote").asText()).isEqualTo("Xuong kip lich giao");
        assertThat(facts.path("lines").get(0).path("producers").findValuesAsText("id")).as("every active producer "
                + "printing the line, this fixture's among them").contains(producer.toString());
        assertThat(facts.path("warehouses").findValuesAsText("id")).as("every active warehouse")
                .contains(DemoData.WAREHOUSE_HCM.toString());
        assertThat(facts.path("warehouses").findValuesAsText("id")).hasSize(jdbc.queryForObject(
                "SELECT count(*) FROM warehouse.warehouse WHERE status = 'ACTIVE'", Integer.class));

        JsonNode costed = cost(id, routed.path("version").asLong(), routed.path("lines").get(0).path("id").asText());
        assertThat(costed.path("status").asText()).isEqualTo("COSTED");
        assertThat(costed.path("lines").get(0).path("unitCost").decimalValue()).isEqualByComparingTo("1500");
        assertThat(costed.path("lines").get(0).path("origin").asText()).isEqualTo("ENTERED");

        JsonNode seenBySales = data(http.asRole(Role.SALES_STAFF, sales, get(REQUESTS + "/" + id))
                .andExpect(status().isOk()));
        assertThat(seenBySales.path("status").asText()).isEqualTo("COSTED");
        assertThat(seenBySales.toString()).as("no producer for Sales").doesNotContain(producer.toString());
        assertThat(seenBySales.path("lines").get(0).path("sku").asText()).isEqualTo(issued.sku());
        assertThat(seenBySales.path("actions").toString()).contains("DRAW_QUOTE");
        assertThat(seenBySales.toString()).doesNotContain("1500");
        http.asRole(Role.SALES_STAFF, sales, get(REQUESTS + "/" + id + "/costs")).andExpect(status().isForbidden());
        http.asRole(Role.SALES_STAFF, sales, get(REQUESTS + "/" + id + "/costing-facts"))
                .andExpect(status().isForbidden());
        http.asRole(Role.SALES_MANAGER, new StaffFixtures(jdbc, tx, entityManager).staff("SALES_MANAGER"),
                get(REQUESTS + "/" + id + "/costing-facts")).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("owner 18/12: a line below its SKU's MOQ is let through with a note saying why (400 without one); the "
            + "prefill names the MOQ, the detail shows the note")
    void belowTheMoqWithANote() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50).sku();
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE catalog.standard_price_tier t SET min_quantity = 20
                  FROM catalog.standard_price p, product.customer_skus c JOIN product.variants v ON v.id = c.variant_id
                 WHERE t.standard_price_id = p.id AND p.sku = v.sku AND c.sku = ?
                   AND t.min_quantity = (SELECT min(t2.min_quantity) FROM catalog.standard_price_tier t2
                                          WHERE t2.standard_price_id = p.id)""", sku));

        JsonNode draft = data(http.asRole(Role.SALES_STAFF, sales, get(REQUESTS + "/prefill")
                .param("customerId", customer.toString()).param("skus", sku)).andExpect(status().isOk()));
        assertThat(draft.at("/lines/0/moq").asInt()).isEqualTo(20);

        send(Role.SALES_STAFF, sales, post(REQUESTS), create(Identifiers.newId(), "REORDER", Map.of(sku, 10)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PRICING_REQUEST_BELOW_MOQ_NOTE_REQUIRED"));
        Map<String, Object> body = create(Identifiers.newId(), "REORDER", Map.of(sku, 10));
        body.put("belowMoqNote", "Khach chot gia don nho");
        JsonNode created = data(send(Role.SALES_STAFF, sales, post(REQUESTS), body).andExpect(status().isCreated()));
        assertThat(created.path("belowMoqNote").asText()).isEqualTo("Khach chot gia don nho");
        assertThat(data(http.asRole(Role.PRODUCTION_COORDINATOR, coordinator, get(REQUESTS + "/"
                + created.path("id").asText())).andExpect(status().isOk())).path("belowMoqNote").asText())
                .isEqualTo("Khach chot gia don nho");
        assertThat(confirm(Map.of(sku, 20)).path("belowMoqNote").isTextual()).as("at the MOQ: no note").isFalse();
    }

    @Test
    @DisplayName("returned by the coordinator, revised (the old one SUPERSEDED), returned from costing, cancelled")
    void returnReviseCancel() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50).sku();
        JsonNode first = confirm(Map.of(sku, 10));
        UUID id = UUID.fromString(first.path("id").asText());

        JsonNode returned = data(send(Role.PRODUCTION_COORDINATOR, coordinator, post(REQUESTS + "/" + id
                + "/route-return"), Map.of("version", first.path("version").asLong(), "reason", "Thieu ngay giao"))
                .andExpect(status().isOk()));
        assertThat(returned.path("status").asText()).isEqualTo("RETURNED");
        assertThat(returned.path("returned").path("from").asText()).isEqualTo("ROUTING");

        Map<String, Object> revision = create(null, null, Map.of(sku, 12));
        revision.keySet().removeAll(List.of("requestId", "source", "customerId"));
        revision.put("version", returned.path("version").asLong());
        revision.put("revisionReason", "Khach tang so thung");
        JsonNode second = data(send(Role.SALES_STAFF, sales, post(REQUESTS + "/" + id + "/revisions"), revision)
                .andExpect(status().isCreated()));
        UUID secondId = UUID.fromString(second.path("id").asText());
        assertThat(second.path("revisionNo").asInt()).isEqualTo(2);
        assertThat(second.path("requestNumber").asText()).isEqualTo(first.path("requestNumber").asText());
        assertThat(second.path("status").asText()).isEqualTo("AWAITING_ROUTE");
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.pricing_request WHERE id = ?", String.class, id))
                .isEqualTo("SUPERSEDED");
        assertThat(jdbc.queryForObject("SELECT revision_reason FROM ordering.pricing_request WHERE id = ?",
                String.class, secondId)).isEqualTo("Khach tang so thung");

        JsonNode routed = data(feasible(secondId, second.path("version").asLong()).andExpect(status().isOk()));
        JsonNode costReturned = data(send(Role.ACCOUNTANT, accountant, post(REQUESTS + "/" + secondId
                + "/cost-return"), Map.of("version", routed.path("version").asLong(), "reason", "Sai quy cach"))
                .andExpect(status().isOk()));
        assertThat(costReturned.path("returned").path("from").asText()).isEqualTo("COSTING");

        JsonNode cancelled = data(send(Role.SALES_STAFF, sales, post(REQUESTS + "/" + secondId + "/cancellation"),
                Map.of("version", costReturned.path("version").asLong(), "reason", "Khach thoi"))
                .andExpect(status().isOk()));
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        send(Role.SALES_STAFF, sales, post(REQUESTS + "/" + secondId + "/cancellation"),
                Map.of("version", cancelled.path("version").asLong(), "reason", "Lan nua"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRICING_REQUEST_STATE_INVALID"));
    }

    @Test
    @DisplayName("decision of 19/12: cancelling a request confirmed from a design request opens the design request "
            + "again in the same step (a revision does not); Sales confirm it anew")
    void cancelReopensTheDesignRequest() throws Exception {
        CustomerSkuRows.Issued issued = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 50);
        UUID project = ReferenceRows.designProject(jdbc, customer);
        UUID design = CustomerSkuRows.designOf(jdbc, issued);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE design.design_draft SET project_id = ? WHERE id = ?",
                project, design));
        UUID designRequest = designRequest(project, design, 40);
        Map<String, Object> body = create(Identifiers.newId(), "QUOTE_REQUEST", Map.of(issued.sku(), 40));
        body.put("sourceQuoteRequestId", designRequest);
        JsonNode first = data(send(Role.SALES_STAFF, sales, post(REQUESTS), body).andExpect(status().isCreated()));
        UUID id = UUID.fromString(first.path("id").asText());

        JsonNode returned = data(send(Role.PRODUCTION_COORDINATOR, coordinator, post(REQUESTS + "/" + id
                + "/route-return"), Map.of("version", first.path("version").asLong(), "reason", "Thieu ngay giao"))
                .andExpect(status().isOk()));
        Map<String, Object> revision = create(null, null, Map.of(issued.sku(), 45));
        revision.keySet().removeAll(List.of("requestId", "source", "customerId"));
        revision.put("version", returned.path("version").asLong());
        revision.put("revisionReason", "Khach tang so thung");
        JsonNode second = data(send(Role.SALES_STAFF, sales, post(REQUESTS + "/" + id + "/revisions"), revision)
                .andExpect(status().isCreated()));
        assertThat(designRequestStatus(designRequest)).as("a revision answers it still").isEqualTo("CLOSED");

        send(Role.SALES_STAFF, sales, post(REQUESTS + "/" + second.path("id").asText() + "/cancellation"),
                Map.of("version", second.path("version").asLong(), "reason", "Khach doi y")).andExpect(status().isOk());
        assertThat(designRequestStatus(designRequest)).isEqualTo("OPEN");
        assertThat(jdbc.queryForObject("SELECT closed_at IS NULL AND closed_by IS NULL AND close_reason IS NULL "
                + "FROM design.design_project_quote_request WHERE id = ?", Boolean.class, designRequest)).isTrue();

        Map<String, Object> again = create(Identifiers.newId(), "QUOTE_REQUEST", Map.of(issued.sku(), 40));
        again.put("sourceQuoteRequestId", designRequest);
        JsonNode anew = data(send(Role.SALES_STAFF, sales, post(REQUESTS), again).andExpect(status().isCreated()));
        assertThat(anew.path("id").asText()).isNotEqualTo(second.path("id").asText());
        assertThat(designRequestStatus(designRequest)).isEqualTo("CLOSED");
    }

    private String designRequestStatus(UUID designRequest) {
        return jdbc.queryForObject("SELECT status FROM design.design_project_quote_request WHERE id = ?", String.class,
                designRequest);
    }

    @Test
    @DisplayName("an identical request takes the earlier costs at the feasibility confirmation: COSTED, REUSED")
    void identicalRequestReusesCosts() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50).sku();
        JsonNode first = confirm(Map.of(sku, 10));
        UUID firstId = UUID.fromString(first.path("id").asText());
        JsonNode routed = data(feasible(firstId, first.path("version").asLong()).andExpect(status().isOk()));
        cost(firstId, routed.path("version").asLong(), routed.path("lines").get(0).path("id").asText());

        JsonNode second = confirm(Map.of(sku, 10));
        UUID secondId = UUID.fromString(second.path("id").asText());
        JsonNode reused = data(feasible(secondId, second.path("version").asLong()).andExpect(status().isOk()));
        assertThat(reused.path("status").asText()).isEqualTo("COSTED");
        assertThat(reused.path("costed").path("reusedFromId").asText()).isEqualTo(firstId.toString());
        JsonNode costs = data(http.asRole(Role.ACCOUNTANT, accountant, get(REQUESTS + "/" + secondId + "/costs"))
                .andExpect(status().isOk()));
        assertThat(costs.path("lines").get(0).path("origin").asText()).isEqualTo("REUSED");
        assertThat(costs.path("reusedFrom").path("id").asText()).isEqualTo(firstId.toString());

        // The reused sheet names the request its source costed, in the list and in the detail ("Nguồn: Dùng lại").
        JsonNode listed = data(http.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/cost-sheets")
                .param("pricingRequestId", secondId.toString())).andExpect(status().isOk())).at("/items");
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).path("origin").asText()).isEqualTo("REUSED");
        JsonNode source = listed.get(0).path("sourceSheet");
        assertThat(source.path("sku").asText()).isEqualTo(sku);
        assertThat(source.path("pricingRequestId").asText()).isEqualTo(firstId.toString());
        assertThat(source.path("pricingRequestNumber").asText()).isEqualTo(first.path("requestNumber").asText());
        JsonNode detail = data(http.asRole(Role.ACCOUNTANT, accountant, get("/api/v1/cost-sheets/"
                + listed.get(0).path("id").asText())).andExpect(status().isOk()));
        assertThat(detail.path("sourceSheet")).isEqualTo(source);
    }

    @Test
    @DisplayName("each role kept to its step: Sales confirm no feasibility and enter no cost; the coordinator enters no "
            + "cost; "
            + "another salesperson's customer reads as missing")
    void eachRoleItsOwnStep() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50).sku();
        JsonNode request = confirm(Map.of(sku, 10));
        UUID id = UUID.fromString(request.path("id").asText());
        String lineId = request.path("lines").get(0).path("id").asText();
        Map<String, Object> confirmation = Map.of("version", request.path("version").asLong());
        send(Role.SALES_STAFF, sales, post(REQUESTS + "/" + id + "/feasibility-confirmation"), confirmation)
                .andExpect(status().isForbidden());
        send(Role.ACCOUNTANT, accountant, post(REQUESTS + "/" + id + "/feasibility-confirmation"), confirmation)
                .andExpect(status().isForbidden());
        Map<String, Object> costs = Map.of("version", request.path("version").asLong(),
                "lines", List.of(Map.of("lineId", lineId, "unitCost", 1500)));
        send(Role.SALES_STAFF, sales, post(REQUESTS + "/" + id + "/costs"), costs).andExpect(status().isForbidden());
        send(Role.PRODUCTION_COORDINATOR, coordinator, post(REQUESTS + "/" + id + "/costs"), costs)
                .andExpect(status().isForbidden());

        UUID other = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_STAFF");
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE customer.customer SET sales_owner_id = ?, sales_owner_since = NOW(),
                       sales_owner_state = 'ASSIGNED' WHERE id = ?""", other, customer));
        http.asRole(Role.SALES_STAFF, sales, get(REQUESTS + "/" + id)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PRICING_REQUEST_NOT_FOUND"));
        assertThat(data(http.asRole(Role.SALES_STAFF, other, get(REQUESTS + "/" + id))
                .andExpect(status().isOk())).path("id").asText()).isEqualTo(id.toString());
    }

    @Test
    @DisplayName("the step reminder is sent once: written with its event, not again on the next run")
    void reminderOnce() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50).sku();
        UUID id = UUID.fromString(confirm(Map.of(sku, 10)).path("id").asText());

        service.sendNotices(Duration.ofDays(60), 500);
        Timestamp reminded = jdbc.queryForObject("SELECT route_reminded_at FROM ordering.pricing_request WHERE id = ?",
                Timestamp.class, id);
        assertThat(reminded).isNotNull();
        service.sendNotices(Duration.ofDays(60), 500);
        assertThat(jdbc.queryForObject("SELECT route_reminded_at FROM ordering.pricing_request WHERE id = ?",
                Timestamp.class, id)).isEqualTo(reminded);
    }

    @Test
    @DisplayName("the costing facts leave out a design's files the design module cannot hand out, and still answer: "
            + "its refusal does not mark the facts' transaction rollback-only")
    void factsWithoutTheDesignFiles() throws Exception {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50).sku();
        JsonNode request = confirm(Map.of(sku, 10));
        UUID id = UUID.fromString(request.path("id").asText());
        feasible(id, request.path("version").asLong()).andExpect(status().isOk());
        org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.CONFLICT, "Legacy snapshot"))
                .when(designs).verifySnapshot(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        JsonNode facts = data(http.asRole(Role.ACCOUNTANT, accountant, get(REQUESTS + "/" + id + "/costing-facts"))
                .andExpect(status().isOk()));
        assertThat(facts.path("lines").get(0).path("sku").asText()).isEqualTo(sku);
        JsonNode link = facts.path("lines").get(0).path("files").path("printReadyUrl");
        assertThat(link.isNull() || link.isMissingNode()).isTrue();
    }

    @Test
    @DisplayName("a REORDER takes the design project of its lines' SKUs: confirmed feasible, costed, quote drawn (201); "
            + "lines "
            + "of two projects are refused 409 PRICING_REQUEST_PROJECT_UNRESOLVED at confirmation")
    void reorderQuoteTakesTheProjectOfItsSkus() throws Exception {
        String first = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50).sku();
        String second = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50).sku();
        UUID project = ReferenceRows.designProject(jdbc, customer);

        JsonNode created = data(send(Role.SALES_STAFF, sales, post(REQUESTS),
                create(Identifiers.newId(), "REORDER", new java.util.TreeMap<>(Map.of(first, 10, second, 10))))
                .andExpect(status().isCreated()));
        UUID id = UUID.fromString(created.path("id").asText());
        assertThat(jdbc.queryForObject("SELECT project_id FROM ordering.pricing_request WHERE id = ?", UUID.class, id))
                .isEqualTo(project);
        JsonNode lines = created.path("lines");
        JsonNode routed = data(feasible(id, created.path("version").asLong()).andExpect(status().isOk()));
        JsonNode costed = data(send(Role.ACCOUNTANT, accountant, post(REQUESTS + "/" + id + "/costs"),
                Map.of("version", routed.path("version").asLong(), "lines", List.of(
                        Map.of("lineId", lines.get(0).path("id").asText(), "unitCost", 1500),
                        Map.of("lineId", lines.get(1).path("id").asText(), "unitCost", 1500))))
                .andExpect(status().isOk()));
        assertThat(costed.path("status").asText()).isEqualTo("COSTED");

        JsonNode quote = data(send(Role.SALES_STAFF, sales, post(REQUESTS + "/" + id + "/quote"), Map.of())
                .andExpect(status().isCreated()));
        assertThat(quote.path("lines")).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT project_id FROM ordering.quote WHERE id = ?::uuid", UUID.class,
                quote.path("id").asText())).isEqualTo(project);

        UUID other = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                    VALUES (?, ?, ?, 'Du an khac', 'ACTIVE', NOW())""", other, customer, account);
            jdbc.update("UPDATE design.design_draft SET project_id = ? WHERE id = (SELECT draft_id FROM "
                    + "design.design_snapshot WHERE id = (SELECT design_snapshot_id FROM product.customer_skus "
                    + "WHERE sku = ?))", other, second);
        });
        send(Role.SALES_STAFF, sales, post(REQUESTS), create(Identifiers.newId(), "REORDER",
                new java.util.TreeMap<>(Map.of(first, 10, second, 10)))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRICING_REQUEST_PROJECT_UNRESOLVED"));
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private JsonNode confirm(Map<String, Integer> cartons) throws Exception {
        return data(send(Role.SALES_STAFF, sales, post(REQUESTS), create(Identifiers.newId(), "REORDER", cartons))
                .andExpect(status().isCreated()));
    }

    private Map<String, Object> create(UUID key, String source, Map<String, Integer> cartons) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", key);
        body.put("source", source);
        body.put("customerId", customer);
        body.put("batchCount", 1);
        body.put("requestedDeliveryDate", LocalDate.now(BusinessCalendar.ZONE).plusDays(30).toString());
        body.put("deliveryAddressId", address);
        body.put("lines", cartons.entrySet().stream().map(e -> Map.of("sku", e.getKey(), "cartons", e.getValue(),
                "batchCartons", List.of(e.getValue()))).toList());
        return body;
    }

    /** The coordinator confirms request {@code id} feasible, with no note. */
    private ResultActions feasible(UUID id, long version) throws Exception {
        return send(Role.PRODUCTION_COORDINATOR, coordinator, post(REQUESTS + "/" + id + "/feasibility-confirmation"),
                Map.of("version", version));
    }

    private JsonNode cost(UUID id, long version, String lineId) throws Exception {
        return data(send(Role.ACCOUNTANT, accountant, post(REQUESTS + "/" + id + "/costs"),
                Map.of("version", version, "lines", List.of(Map.of("lineId", lineId, "unitCost", 1500))))
                .andExpect(status().isOk()));
    }

    private ResultActions send(Role role, UUID user,
                               org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
                               Object body) throws Exception {
        return http.asRole(role, user, request.contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(body)));
    }

    private UUID shippingAddress(UUID of) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.address (id, customer_id, type, recipient_name, phone, line1, ward, ward_code,
                                              province, province_code, country, is_default, version, created_at)
                VALUES (?, ?, 'SHIPPING', 'Nguyen Van An', '0901234567', '12 Le Loi', 'Phuong Ben Nghe', '26734',
                        'TP HCM', '79', 'VN', TRUE, 0, NOW())""", id, of));
        return id;
    }

    private UUID designRequest(UUID project, UUID design, int cartons) {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_project_quote_request (id, project_id, requested_by,
                        desired_delivery_date, status, delivery_address_id, address_key, created_at)
                    VALUES (?, ?, ?, ?, 'OPEN', ?, ?, NOW())""", id, project, account,
                    LocalDate.now(BusinessCalendar.ZONE).plusDays(30), address, address);
            jdbc.update("INSERT INTO design.design_project_quote_request_line (request_id, draft_id, cartons) "
                    + "VALUES (?, ?, ?)", id, design, cartons);
        });
        return id;
    }

    private JsonNode data(ResultActions result) throws Exception {
        return dataOf(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode dataOf(String body) {
        try {
            return mapper.readTree(body).path("data");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
