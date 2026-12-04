package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.order.api.QuotesFromRequests;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How a closed quote request reads once a quote was drawn from it (audit round 2 C3, C4): QUOTED on its card whichever
 * of the two events refreshed the card first, and QUOTED in the project dossier.
 */
class QuoteRequestOutcomeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("C3: the answer reads QUOTED whether the close event refreshed the card first (CLOSED) or not (none)")
    void answeredReadsQuoted() {
        UUID quote = UUID.randomUUID();
        ObjectNode refreshedFirst = JSON.createObjectNode().put("status", "CLOSED").put("outcome", "CLOSED");
        assertThat(QuoteRequestAnswers.answered(refreshedFirst, quote, "QT-1").path("outcome").asText())
                .isEqualTo("QUOTED");
        ObjectNode open = JSON.createObjectNode().put("status", "OPEN");
        open.putNull("outcome");
        ObjectNode answered = QuoteRequestAnswers.answered(open, quote, "QT-1");
        assertThat(answered.path("outcome").asText()).isEqualTo("QUOTED");
        assertThat(answered.path("status").asText()).isEqualTo("CLOSED");
        assertThat(answered.path("quoteId").asText()).isEqualTo(quote.toString());
        ObjectNode closedByStaff = JSON.createObjectNode().put("outcome", "CLOSED_BY_STAFF");
        assertThat(QuoteRequestAnswers.answered(closedByStaff, quote, "QT-1").path("outcome").asText())
                .as("an outcome of its own is kept").isEqualTo("CLOSED_BY_STAFF");
    }

    @Test
    @DisplayName("C4: the dossier says QUOTED for a request a quote was drawn from; CLOSED_BY_STAFF and MERGED win")
    void dossierOutcome() {
        assertThat(ProjectDossierService.outcome(request("CLOSED", null), true)).isEqualTo("QUOTED");
        assertThat(ProjectDossierService.outcome(request("CLOSED", null), false)).isEqualTo("CLOSED");
        assertThat(ProjectDossierService.outcome(request("CLOSED", "Khach huy"), true)).isEqualTo("CLOSED_BY_STAFF");
        assertThat(ProjectDossierService.outcome(request("OPEN", null), true)).isNull();
    }

    @Test
    @DisplayName("C4: the request key the dossier looks a quote up by is the one the quote was drawn with")
    void requestKeyIsStable() {
        UUID request = UUID.fromString("00000000-0000-4000-8000-000000000001");
        assertThat(QuotesFromRequests.requestKeyOf(QuotesFromRequests.Scope.PROJECT, request))
                .isEqualTo(UUID.nameUUIDFromBytes(("quote-from-request:PROJECT:" + request)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static QuoteRequests.ProjectRequest request(String status, String closeReason) {
        return new QuoteRequests.ProjectRequest(UUID.randomUUID(), UUID.randomUUID(), "Du an", UUID.randomUUID(),
                LocalDate.now(), Instant.now(), status, List.of(), closeReason, null);
    }
}
