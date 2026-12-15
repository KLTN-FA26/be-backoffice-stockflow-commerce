package com.stockflow.product;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.support.DemoData;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * The print configuration's HTTP calls for the integration tests: a token per role over the seeded grants, the status
 * checked with the body in the message, and the seed's ids (V20270410000200: {@code md5('print-method:<code>')}).
 */
final class PrintRuleApi {

    static final String JSON = "application/json";

    /** The demo cup with an active paper-white template (V20261124000600). */
    static final UUID DEMO_VARIANT = DemoData.demoId("demo:wf02:variant:LY-GIAY-DEMO-12OZ");
    static final UUID DEMO_TEMPLATE = DemoData.demoId("demo:wf02:template:LY-GIAY-DEMO-12OZ");

    private final MockMvc mvc;
    private final JwtDecoder decoder;
    private final ObjectMapper json;
    private final UUID user;

    PrintRuleApi(MockMvc mvc, JwtDecoder decoder, ObjectMapper json, UUID user) {
        this.mvc = mvc;
        this.decoder = decoder;
        this.json = json;
        this.user = user;
    }

    static UUID method(String code) {
        return DemoData.demoId("print-method:" + code);
    }

    static UUID type(String code) {
        return DemoData.demoId("print-product-type:" + code);
    }

    String token(String role) {
        String token = UUID.randomUUID().toString();
        when(decoder.decode(token)).thenReturn(Jwt.withTokenValue(token).header("alg", "RS256")
                .subject(user.toString()).claim("roles", List.of(role)).build());
        return "Bearer " + token;
    }

    /** Sends {@code request} as {@code role} and answers the body once the status is {@code status}. */
    JsonNode call(String role, MockHttpServletRequestBuilder request, int status) throws Exception {
        var response = mvc.perform(request.header("Authorization", token(role))).andReturn().getResponse();
        String text = response.getContentAsString();
        assertThat(response.getStatus()).as("HTTP status, body " + text).isEqualTo(status);
        return text.isEmpty() ? json.nullNode() : json.readTree(text);
    }

    JsonNode data(String role, MockHttpServletRequestBuilder request, int status) throws Exception {
        return call(role, request, status).path("data");
    }

    MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.contentType(JSON).content(json.writeValueAsString(body));
    }

    /** The error code of a refusal. */
    static String code(JsonNode body) {
        return body.path("errorCode").asText();
    }
}
