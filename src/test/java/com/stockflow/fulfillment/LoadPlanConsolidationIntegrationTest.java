package com.stockflow.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ThreadStatements;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The consolidation switch on load plans (VC-13; HOP-DONG-API §1.11, F11): off by default, a plan carries the goods of
 * one customer to one address - refused in the backend at creation and when its shipments change, whatever the form
 * does; on, it combines as before. Each plan keeps the switch it was created under; the candidates of a plan that holds
 * one key are that key's.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.fulfillment.packing.dim-divisor=6000", "stockflow.fulfillment.load-planning.solver-budget=PT2S",
        "stockflow.fulfillment.load-planning.solver-wall-limit=PT2S",
        "stockflow.test.context=freight-booking",
        "stockflow.fulfillment.ahamove.mode=fake",
        "stockflow.security.secrets.key=",
        "stockflow.upload-inspection.enabled=false",
        "stockflow.fulfillment.carrier-booking-sweep-interval=PT24H", ThreadStatements.PROPERTY})
class LoadPlanConsolidationIntegrationTest extends FreightBookingSupport {

    /** A shipment of an order going to {@code line1} in Bến Nghé, Hồ Chí Minh. */
    private UUID shipmentTo(String line1) throws Exception {
        OrderSummary order = order(1);
        UUID shipment = packed(order);
        deliverTo(order.orderId(), line1);
        return shipment;
    }

    /** The shipment's order handed to another customer of the demo seed - same address, another customer. */
    private void otherCustomer(UUID shipment) {
        UUID other = jdbc.queryForObject("SELECT id FROM customer.customer WHERE id <> ? ORDER BY id LIMIT 1",
                UUID.class, DemoData.CUSTOMER_ID);
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("UPDATE ordering.customer_order SET customer_id = ? WHERE id = (SELECT order_id FROM "
                    + "fulfillment.shipment WHERE id = ?)", other, shipment);
        });
    }

    private org.springframework.test.web.servlet.ResultActions create(List<UUID> shipments) throws Exception {
        return dispatch(body(post(PLANS), "{\"requestId\":\"" + UUID.randomUUID() + "\",\"warehouseId\":\"" + HCM
                + "\",\"shipmentIds\":" + ids(shipments) + ",\"vehicleTypeIds\":[\"" + truck
                + "\"],\"selectionMode\":\"SINGLE_TYPE\"}"));
    }

    @Test
    @DisplayName("off (the default): another customer, or the same customer at another address, is 409 "
            + "LOAD_PLAN_CONSOLIDATION_OFF naming the first shipment of the second key; one customer to one address "
            + "(written differently) is a plan")
    void offRefusesASecondKey() throws Exception {
        UUID first = shipmentTo("12 Lê Lợi");
        UUID sameKey = shipmentTo("  12   LÊ LỢI ");
        UUID otherAddress = shipmentTo("99 Hai Bà Trưng");
        UUID otherCustomer = shipmentTo("12 Lê Lợi");
        otherCustomer(otherCustomer);

        create(List.of(first, otherAddress)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_CONSOLIDATION_OFF"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("shipmentIds"))
                .andExpect(jsonPath("$.fieldErrors[0].message").value(otherAddress.toString()));
        create(List.of(first, otherCustomer)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_CONSOLIDATION_OFF"))
                .andExpect(jsonPath("$.fieldErrors[0].message").value(otherCustomer.toString()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fulfillment.load_plan_package WHERE shipment_id IN (?, ?) "
                + "AND active", Long.class, otherAddress, otherCustomer)).as("nothing claimed").isZero();

        JsonNode plan = data(create(List.of(first, sameKey)).andExpect(status().isCreated()));
        assertThat(plan.path("consolidationAllowed").asBoolean()).isFalse();
        inputs(plan, List.of(first, sameKey, otherAddress)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_CONSOLIDATION_OFF"));
    }

    @Test
    @DisplayName("on: any mix, as before the switch; a plan created on keeps combining after the switch goes off, and "
            + "one created off stays one key after it goes on")
    void theSnapshotRules() throws Exception {
        UUID a = shipmentTo("1 Đồng Khởi");
        UUID b = shipmentTo("2 Đồng Khởi");
        UUID c = shipmentTo("3 Đồng Khởi");
        UUID d = shipmentTo("4 Đồng Khởi");

        consolidation(true);
        JsonNode combining = data(create(List.of(a, b)).andExpect(status().isCreated()));
        assertThat(combining.path("consolidationAllowed").asBoolean()).isTrue();
        consolidation(false);
        JsonNode one = data(create(List.of(c)).andExpect(status().isCreated()));
        assertThat(one.path("consolidationAllowed").asBoolean()).isFalse();

        consolidation(true);
        inputs(one, List.of(c, d)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("LOAD_PLAN_CONSOLIDATION_OFF"));
        consolidation(false);
        JsonNode reread = data(dispatch(get(PLANS + "/" + combining.path("loadPlanId").asText()))
                .andExpect(status().isOk()));
        inputs(reread, List.of(a, b, d)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT consolidation_allowed FROM fulfillment.load_plan WHERE id = ?::uuid",
                Boolean.class, combining.path("loadPlanId").asText())).isTrue();
    }

    @Test
    @DisplayName("candidates carry the customer, the delivery key and the address line; for a plan created off that "
            + "holds a key, only that key's shipments are offered (its own counted free)")
    void candidatesOfAPlan() throws Exception {
        UUID mine = shipmentTo("7 Pasteur");
        UUID same = shipmentTo("7 pasteur");
        UUID elsewhere = shipmentTo("8 Pasteur");
        Map<String, JsonNode> all = candidates(null);
        JsonNode plan = data(create(List.of(mine)).andExpect(status().isCreated()));

        assertThat(all).containsKeys(mine.toString(), same.toString(), elsewhere.toString());
        JsonNode first = all.get(mine.toString());
        assertThat(first.path("customerId").asText()).isEqualTo(DemoData.CUSTOMER_ID.toString());
        assertThat(first.path("deliveryKey").asText()).isEqualTo(all.get(same.toString()).path("deliveryKey").asText());
        assertThat(first.path("deliveryKey").asText())
                .isNotEqualTo(all.get(elsewhere.toString()).path("deliveryKey").asText());
        assertThat(first.path("deliveryAddressLine").asText()).isEqualTo("7 Pasteur, Bến Nghé, Hồ Chí Minh");

        Map<String, JsonNode> ofPlan = candidates(plan.path("loadPlanId").asText());
        assertThat(ofPlan).containsKeys(mine.toString(), same.toString()).doesNotContainKey(elsewhere.toString());
    }

    private Map<String, JsonNode> candidates(String loadPlanId) throws Exception {
        var request = get(BASE + "/load-plan-candidates").param("warehouseId", HCM.toString());
        if (loadPlanId != null) {
            request = request.param("loadPlanId", loadPlanId);
        }
        Map<String, JsonNode> out = new java.util.HashMap<>();
        List<JsonNode> rows = new ArrayList<>();
        data(dispatch(request).andExpect(status().isOk())).forEach(rows::add);
        rows.forEach(r -> out.put(r.path("shipmentId").asText(), r));
        return out;
    }
}
