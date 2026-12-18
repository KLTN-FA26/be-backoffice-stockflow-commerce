package com.stockflow.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Role;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * "Chốt yêu cầu" over HTTP (HOP-DONG-API 2.4, 2.5; ADR-0022): Sales answer a customer's quote request by confirming a
 * pricing request from it - what drawing a quote straight from the request did before the quote rework. The form is
 * prefilled from the request and confirmed as it stands, one delivery, to the request's address or the customer's
 * shipping address (one is added when the customer has none). A refused prefill is returned as it is.
 */
public final class QuoteRequestConfirmations {

    private final SecuredMvc http;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public QuoteRequestConfirmations(SecuredMvc http, ObjectMapper json, JdbcTemplate jdbc, TransactionTemplate tx) {
        this.http = http;
        this.json = json;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** Sales {@code sales} confirm a pricing request from the quote request {@code quoteRequest}. */
    public ResultActions confirm(UUID sales, UUID quoteRequest) throws Exception {
        ResultActions prefilled = prefill(sales, quoteRequest);
        if (prefilled.andReturn().getResponse().getStatus() != 200) {
            return prefilled;
        }
        return http.asRole(Role.SALES_STAFF, sales, post("/api/v1/pricing-requests")
                .contentType(MediaType.APPLICATION_JSON).content(createBody(quoteRequest, prefilled)));
    }

    /** The body Sales confirm, from what {@code prefilled} answered. */
    public String createBody(UUID quoteRequest, ResultActions prefilled) throws Exception {
        JsonNode draft = json.readTree(prefilled.andReturn().getResponse().getContentAsString()).path("data");
        UUID customer = UUID.fromString(draft.path("customerId").asText());
        ObjectNode create = json.createObjectNode();
        create.put("requestId", Identifiers.newId().toString());
        create.put("source", draft.path("source").asText());
        create.put("customerId", customer.toString());
        create.put("sourceQuoteRequestId", quoteRequest.toString());
        create.put("batchCount", 1);
        create.put("deliveryAddressId", draft.hasNonNull("deliveryAddressId")
                ? draft.path("deliveryAddressId").asText() : shippingAddress(customer).toString());
        ArrayNode lines = create.putArray("lines");
        for (JsonNode line : draft.path("lines")) {
            ObjectNode out = lines.addObject().put("sku", line.path("sku").asText())
                    .put("cartons", line.path("cartons").asInt());
            if (line.hasNonNull("designId")) {
                out.put("designId", line.path("designId").asText());
            }
            out.putArray("batchCartons").add(line.path("cartons").asInt());
        }
        return create.toString();
    }

    /** What the confirm form starts with (HOP-DONG-API 2.4). */
    public ResultActions prefill(UUID sales, UUID quoteRequest) throws Exception {
        return http.asRole(Role.SALES_STAFF, sales, get("/api/v1/pricing-requests/prefill")
                .param("quoteRequestId", quoteRequest.toString()));
    }

    private UUID shippingAddress(UUID customer) {
        return jdbc.queryForList("SELECT id FROM customer.address WHERE customer_id = ? AND type = 'SHIPPING' "
                + "ORDER BY is_default DESC, id LIMIT 1", UUID.class, customer).stream().findFirst().orElseGet(() -> {
                    UUID id = Identifiers.newId();
                    tx.executeWithoutResult(s -> jdbc.update("""
                            INSERT INTO customer.address (id, customer_id, type, recipient_name, phone, line1, ward,
                                                          ward_code, province, province_code, country, is_default,
                                                          version, created_at)
                            VALUES (?, ?, 'SHIPPING', 'Nguyen Van An', '0901234567', '12 Le Loi', 'Phuong Ben Nghe',
                                    '26734', 'TP HCM', '79', 'VN', TRUE, 0, NOW())""", id, customer));
                    return id;
                });
    }
}
