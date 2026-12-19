package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Flow audit 2026-12-03 round 3, G7: a quote request's card is not quotable while a merge ask on it is pending; since the
 * quote rework it offers Sales CONFIRM_REQUEST (navigation to the back office), and nothing once confirmed.
 */
class CardActionsQuotableTest {

    private final ObjectMapper json = new ObjectMapper();

    private ObjectNode request(String mergeState) {
        ObjectNode payload = json.createObjectNode();
        payload.put("scope", "PROJECT");
        payload.put("status", "OPEN");
        payload.putNull("quoteId");
        ObjectNode line = payload.putArray("lines").addObject();
        line.put("designStatus", "APPROVED");
        line.put("customerSku", "ACME-CUP-01");
        if (mergeState == null) {
            payload.putNull("merge");
        } else {
            payload.putObject("merge").put("state", mergeState);
        }
        return payload;
    }

    @Test
    @DisplayName("every design approved: quotable with no merge ask, or one decided; not while the ask is PENDING")
    void aPendingMergeAskIsNotQuotable() {
        assertThat(CardActions.quotable(request(null))).isTrue();
        assertThat(CardActions.quotable(request("DECLINED"))).isTrue();
        assertThat(CardActions.quotable(request("WITHDRAWN"))).isTrue();
        assertThat(CardActions.quotable(request("PENDING"))).isFalse();
        assertThat(CardActions.of(CardKind.QUOTE_REQUEST, CardState.OPEN, request("PENDING")).staff()).isEmpty();
        assertThat(CardActions.of(CardKind.QUOTE_REQUEST, CardState.OPEN, request(null)).staff())
                .containsExactly(CardActions.CONFIRM_REQUEST);
    }

    @Test
    @DisplayName("a card that names a pricing request or a quote offers nothing more: Sales confirmed it already")
    void aConfirmedCardIsNotQuotable() {
        ObjectNode confirmed = request(null);
        confirmed.put("pricingRequestId", "0195f2c8-0000-7000-8000-000000000001");
        assertThat(CardActions.quotable(confirmed)).isFalse();
        ObjectNode quoted = request(null);
        quoted.put("quoteId", "0195f2c8-0000-7000-8000-000000000002");
        assertThat(CardActions.quotable(quoted)).isFalse();
    }
}
