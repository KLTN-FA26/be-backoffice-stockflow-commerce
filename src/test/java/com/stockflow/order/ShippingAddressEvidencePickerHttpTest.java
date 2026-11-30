package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.support.ChatRows;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * BE-2 review S2-2 over HTTP, for the address change's consent pickers (HOP-DONG-API-2 AC1, AC2): a salesperson who may
 * change the address but may not read the customer's chat - not the owner, no cover, the customer owned by an active
 * one - is answered 200 with an empty list by the message picker, never the customer's words and never a refusal, and
 * still gets an upload slot for a consent on file, the way left to them. The owner is offered the customer's messages.
 *
 * <p>The test profile stores files on the local filesystem, which signs no browser upload: a slot that passes every
 * rule ends at the storage, 503 STORAGE_ERROR, as {@code ReturnRequestHttpTest} reads it.</p>
 */
@SecuredIntegrationTest
// Contracts are signed with a scanned PDF, inspected as every upload is; no ClamAV runs in tests.
@TestPropertySource(properties = "stockflow.upload-inspection.enabled=false")
class ShippingAddressEvidencePickerHttpTest {

    @Autowired MockMvc mockMvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;

    @Test
    @DisplayName("S2-2: another salesperson gets [] from GET shipping-address/evidence/messages and an upload slot "
            + "from POST shipping-address/evidence/uploads; the owner gets the customer's messages")
    void aSalespersonWhoMayNotReadTheChatIsOfferedNoMessagesButMayUpload() throws Exception {
        SecuredMvc http = new SecuredMvc(mockMvc, decoder);
        ConfirmedOrders orders = new ConfirmedOrders(context);
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        CustomerSkuRows.Issued sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 2);
        UUID orderId = orders.signed(customer, ConfirmedOrders.Line.cartons(sku, 2, 6_000)).orderId();
        UUID owner = orders.sales().userId();
        UUID consent = ChatRows.message(jdbc, tx, customer, orderId, "CUSTOMER");
        UUID general = ChatRows.message(jdbc, tx, customer, null, "CUSTOMER");
        UUID other = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_STAFF");
        String base = "/api/v1/orders/" + orderId + "/shipping-address/evidence";

        assertThat(messages(http, other, base)).as("not the customer's Sales: none of their words").isEmpty();
        assertThat(messages(http, owner, base)).as("the owner reads the customer's chat")
                .contains(consent.toString(), general.toString());

        String declaration = """
                {"fileName":"dong-y.pdf","contentType":"application/pdf","sizeBytes":1024,"sha256":"%s"}"""
                .formatted("a".repeat(64));
        http.asRole(Role.SALES_STAFF, other, post(base + "/uploads").contentType(MediaType.APPLICATION_JSON)
                        .content(declaration))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.errorCode").value("STORAGE_ERROR"));
    }

    private List<String> messages(SecuredMvc http, UUID user, String base) throws Exception {
        String body = http.asRole(Role.SALES_STAFF, user, get(base + "/messages")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode data = json.readTree(body).path("data");
        assertThat(data.isArray()).as("a list, never a refusal").isTrue();
        List<String> ids = new ArrayList<>();
        data.forEach(message -> ids.add(message.path("messageId").asText()));
        return ids;
    }
}
