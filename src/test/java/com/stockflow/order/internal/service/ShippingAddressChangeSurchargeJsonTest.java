package com.stockflow.order.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HOP-DONG-API-L6 E: Accounting's worklist and the entry answer an address change's surcharge with {@code pending} - a
 * derived accessor of the record, which Jackson leaves out unless it is named.
 */
class ShippingAddressChangeSurchargeJsonTest {

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @Test
    @DisplayName("pending is in the answer: true before the Accountant enters the surcharge, false after")
    void pendingIsSerialized() throws Exception {
        UUID change = UUID.randomUUID();
        JsonNode waiting = json.valueToTree(new ShippingAddressChanges.SurchargeView(change, UUID.randomUUID(),
                "DH-1", Instant.parse("2026-12-19T03:00:00Z"), UUID.randomUUID(), null, null, null, null, null, null,
                null, null, null));
        assertThat(waiting.path("pending").isBoolean()).isTrue();
        assertThat(waiting.path("pending").asBoolean()).isTrue();

        JsonNode entered = json.valueToTree(new ShippingAddressChanges.SurchargeView(change, UUID.randomUUID(),
                "DH-1", Instant.parse("2026-12-19T03:00:00Z"), UUID.randomUUID(), null, null, null, BigDecimal.ZERO,
                null, null, null, Instant.parse("2026-12-19T04:00:00Z"), UUID.randomUUID()));
        assertThat(entered.path("pending").asBoolean()).isFalse();
        assertThat(entered.has("changeId")).isTrue();
    }
}
