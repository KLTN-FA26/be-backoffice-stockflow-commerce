package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.security.Role;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.SecuredMvc;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.stockflow.chat.ChatOverhaulHttp.STAFF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Flow audit 2026-12-03 round 3, G6: the inbox's longest-wait order is the badge's own time
 * ({@code Conversation#waitingOn}). The order read {@code awaiting_reply_since} alone while the badge read
 * {@code waitingSince}, so a conversation nobody had claimed - waiting longest of all - came last. Times are set far in
 * the past so these rows lead the order whatever else the shared database holds.
 */
@SecuredIntegrationTest
class ConversationWaitingOrderIntegrationTest {

    private static final Instant UNCLAIMED_SINCE = Instant.parse("2001-01-01T00:00:00Z");
    private static final Instant UNANSWERED_SINCE = Instant.parse("2001-01-02T00:00:00Z");
    private static final Instant ANSWERED_LONG_AGO = Instant.parse("2000-06-01T00:00:00Z");

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;

    private ChatOverhaulHttp chat;

    @BeforeEach
    void setUp() {
        chat = new ChatOverhaulHttp(new SecuredMvc(mvc, decoder), jdbc, tx, entityManager, json);
    }

    /** Committed: the pool does not auto-commit, so a bare JdbcTemplate write outside a transaction is rolled back. */
    private void update(String sql, Object... args) {
        tx.executeWithoutResult(status -> jdbc.update(sql, args));
    }

    @Test
    @DisplayName("G6: longest wait first by the badge's time - an unclaimed conversation leads, one waiting on nobody "
            + "comes after every one waiting on Sales")
    void longestWaitFollowsTheBadge() throws Exception {
        UUID sales = chat.people.staff("SALES_STAFF");
        UUID manager = chat.people.staff("SALES_MANAGER");

        // Nobody claimed it, and no customer message is unanswered (opened by a card, say): it waits since it came in.
        UUID unclaimed = chat.openGeneral(chat.portal(), "Chua ai nhan");
        assertThat(chat.statusOf(unclaimed)).isIn("NEW", "QUEUED");
        update("UPDATE chat.conversation SET created_at = ?, awaiting_reply_since = NULL WHERE id = ?",
                Timestamp.from(UNCLAIMED_SINCE), unclaimed);

        // Claimed, answered, then the customer wrote again: it waits since that message.
        ChatOverhaulHttp.Portal bob = chat.portal();
        UUID unanswered = chat.active(bob, sales);
        chat.send(bob, unanswered, "Con hang khong").andExpect(status().isCreated());
        update("UPDATE chat.conversation SET awaiting_reply_since = ? WHERE id = ?",
                Timestamp.from(UNANSWERED_SINCE), unanswered);

        // Answered, older than both: it waits on nobody, so it has no place among those waiting.
        UUID answered = chat.active(chat.portal(), sales);
        update("UPDATE chat.conversation SET created_at = ?, status_changed_at = ? WHERE id = ?",
                Timestamp.from(ANSWERED_LONG_AGO), Timestamp.from(ANSWERED_LONG_AGO), answered);

        JsonNode items = chat.data(chat.staff(Role.SALES_MANAGER, manager,
                get(STAFF + "?sort=WAITING_LONGEST&size=100")).andExpect(status().isOk())).path("items");
        List<String> ids = new ArrayList<>();
        items.forEach(item -> ids.add(item.path("id").asText()));

        assertThat(ids).startsWith(unclaimed.toString(), unanswered.toString());
        assertThat(items.get(0).path("waitingOn").asText()).isEqualTo("SALES_CLAIM");
        assertThat(Instant.parse(items.get(0).path("waitingSince").asText())).isEqualTo(UNCLAIMED_SINCE);
        assertThat(items.get(1).path("waitingOn").asText()).isEqualTo("SALES");
        assertThat(Instant.parse(items.get(1).path("waitingSince").asText())).isEqualTo(UNANSWERED_SINCE);
        if (ids.contains(answered.toString())) {
            assertThat(ids.indexOf(answered.toString())).isGreaterThan(1);
        }
        // The badge's time never goes down along the order while rows wait on someone of ours.
        Instant previous = Instant.MIN;
        for (JsonNode item : items) {
            String on = item.path("waitingOn").asText();
            if (on.equals("CUSTOMER") || on.equals("NONE") || item.path("waitingSince").isMissingNode()
                    || item.path("waitingSince").isNull()) {
                break;
            }
            Instant since = Instant.parse(item.path("waitingSince").asText());
            assertThat(since).isAfterOrEqualTo(previous);
            previous = since;
        }
    }
}
