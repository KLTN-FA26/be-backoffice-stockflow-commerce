package com.stockflow.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * How the tests hand a vehicle over since 04/12/2026 (kltn-docs 09 §4.2 step 8): print the document pack, read the
 * load for the print and its documents, tick every one and confirm - nothing is scanned. Written once here so the
 * integration tests that only need a vehicle gone say {@code HandoverFlow.confirm(...)} and the ones that attack the
 * handover use its steps one by one. The caller says how a request is sent (its token, its role).
 */
public final class HandoverFlow {

    /** Sends a request as the test's dispatcher (or whoever the test chose). */
    @FunctionalInterface
    public interface Send {
        ResultActions apply(MockHttpServletRequestBuilder request) throws Exception;
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private HandoverFlow() {
    }

    /** {@code POST /loads/{id}/document-pack}, as the client sends it: it accepts a PDF or the JSON of a refusal. */
    public static ResultActions print(Send send, String loads, Object loadId) throws Exception {
        return send.apply(post(loads + "/" + loadId + "/document-pack")
                .accept(MediaType.APPLICATION_PDF, MediaType.APPLICATION_JSON));
    }

    /** The load's JSON ({@code data}). */
    public static JsonNode load(Send send, String loads, Object loadId) throws Exception {
        return JSON.readTree(send.apply(get(loads + "/" + loadId)).andReturn().getResponse().getContentAsString())
                .path("data");
    }

    /**
     * The handover's JSON body for the load's latest print: {@code version}, its {@code printId}, and the key of every
     * document of that print when {@code ticked} (none when not).
     */
    public static String body(JsonNode load, long version, boolean ticked, String note) {
        ObjectNode body = JSON.createObjectNode();
        body.put("version", version);
        body.put("printId", load.path("documentPack").path("printId").asText(null));
        ArrayNode keys = body.putArray("confirmedDocuments");
        if (ticked) {
            load.path("documentPack").path("documents").forEach(d -> keys.add(d.path("key").asText()));
        }
        if (note != null) {
            body.put("note", note);
        }
        return body.toString();
    }

    /**
     * Prints the pack and confirms the handover, every document ticked. The print's own refusal (no driver, a carton to
     * reprint, ...) is answered as it is, so a test that expects the handover refused for it still sees that refusal.
     */
    public static ResultActions confirm(Send send, String loads, Object loadId) throws Exception {
        return confirm(send, loads, loadId, null, true);
    }

    /**
     * As {@link #confirm(Send, String, Object)} with the version the dispatcher saw ({@code null}: the load's own now)
     * and whether every document is ticked.
     */
    public static ResultActions confirm(Send send, String loads, Object loadId, Long version, boolean ticked)
            throws Exception {
        long seen = version != null ? version : load(send, loads, loadId).path("version").asLong();
        ResultActions printed = print(send, loads, loadId);
        if (printed.andReturn().getResponse().getStatus() != 200) {
            return printed;
        }
        JsonNode load = load(send, loads, loadId);
        return send.apply(post(loads + "/" + loadId + "/handover").contentType(MediaType.APPLICATION_JSON)
                .content(body(load, seen, ticked, null)));
    }
}
