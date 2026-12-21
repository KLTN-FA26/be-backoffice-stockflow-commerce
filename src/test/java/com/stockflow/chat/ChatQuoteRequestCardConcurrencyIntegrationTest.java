package com.stockflow.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.internal.service.ConversationWriter;
import com.stockflow.chat.internal.service.DocumentCards;
import com.stockflow.chat.internal.service.QuoteRequestAnswers;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.QuoteDrawnFromRequest;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * A project's quote request card under the listeners that write it at the same moment (kltn-docs 16 §4.2, BR-11): each
 * runs on its own thread, in its own transaction, after one publishing transaction committed. Seen on the main flow
 * (2026-12-16): a design approved publishes {@code DesignReviewed} and {@code DesignProjectQuoteRequestReady}; a quote
 * drawn from the request publishes {@code QuoteDrawnFromRequest} and {@code DesignProjectQuoteRequestClosed}. One of the
 * two lost with {@code ObjectOptimisticLockingFailureException} and its event stayed incomplete until a restart.
 *
 * <p>The listeners' work is called as {@code ChatCardListener} and {@code QuoteRequestAnswersListener} call it, on two
 * threads, and the meeting is made certain rather than hoped for: the test holds the card's conversation row, starts
 * the listeners one after the other and lets go only once each waits for that row. Before the fix the refresh had read
 * the card by then, and wrote back a stale copy after the other's commit ({@code twoRefreshesAtOnce} and
 * {@code theAnswerThenTheClosingRefresh} failed; the third order never did, and is here to show both orders end the
 * same).</p>
 */
@SecuredIntegrationTest
class ChatQuoteRequestCardConcurrencyIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(8);

    // The beans ChatProjectConversationIntegrationTest overrides, so both classes share one application context.
    @MockitoBean JwtDecoder decoder;
    @MockitoBean QuoteRequests quoteRequests;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired DocumentCards documentCards;
    @Autowired QuoteRequestAnswers answers;

    private UUID customer;
    private UUID account;
    private UUID sales;
    private UUID project;
    private UUID design;
    private UUID requestId;

    @BeforeEach
    void setUp() {
        StaffFixtures people = new StaffFixtures(jdbc, tx, entityManager);
        account = people.staff("CUSTOMER");
        sales = people.staff("SALES_STAFF");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", account,
                customer));
        project = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
                VALUES (?, ?, ?, 'Du an cung luc', 'ACTIVE', NOW())""", project, customer, account));
        design = Identifiers.newId();
        requestId = Identifiers.newId();
    }

    @Test
    @DisplayName("design approved: DesignReviewed and DesignProjectQuoteRequestReady refresh the card at once - both "
            + "complete, the card shows the design approved, written once")
    void twoRefreshesAtOnce() throws Exception {
        requestIs("OPEN", "PENDING_REVIEW", null);
        documentCards.projectQuoteRequested(requestId);
        Map<String, Object> card = card();
        assertThat(payload().path("approvedCount").asInt()).isZero();

        // The design is approved; the request is ready to be quoted.
        requestIs("OPEN", "APPROVED", "ACME-CUP-01");
        when(quoteRequests.openProjectRequestsOf(design)).thenReturn(List.of(requestId));
        atTheSameMoment((UUID) card.get("conversation_id"),
                // ChatCardListener.on(DesignReviewed)
                () -> documentCards.designChanged(design),
                // ChatCardListener.on(DesignProjectQuoteRequestReady)
                () -> documentCards.projectQuoteRequestChanged(requestId));

        assertThat(payload().path("approvedCount").asInt()).isEqualTo(1);
        assertThat(payload().path("lines").get(0).path("designStatus").asText()).isEqualTo("APPROVED");
        assertThat(card().get("card_state")).isEqualTo("OPEN");
        assertThat(((Number) card().get("version")).longValue())
                .as("the second listener found the card as the first left it: nothing more to write")
                .isEqualTo(((Number) card.get("version")).longValue() + 1);
    }

    @Test
    @DisplayName("quote drawn from the request: the answer, then the request's closing refresh, at once - both "
            + "complete, the card is ACTED and keeps the quote")
    void theAnswerThenTheClosingRefresh() throws Exception {
        UUID quote = answeredAtOnce(true);

        assertAnswered(quote);
    }

    @Test
    @DisplayName("quote drawn from the request: the closing refresh, then the answer, at once - the same card")
    void theClosingRefreshThenTheAnswer() throws Exception {
        UUID quote = answeredAtOnce(false);

        assertAnswered(quote);
    }

    /** Sales draw the quote from the request: its two events' listeners at once, in the order given. */
    private UUID answeredAtOnce(boolean answerFirst) throws Exception {
        requestIs("OPEN", "APPROVED", "ACME-CUP-01");
        documentCards.projectQuoteRequested(requestId);
        UUID conversation = (UUID) card().get("conversation_id");
        UUID quote = quote();
        requestIs("CLOSED", "APPROVED", "ACME-CUP-01");
        QuoteDrawnFromRequest drawn = new QuoteDrawnFromRequest(quote, "QT-CUNG-LUC", customer, "PROJECT", requestId,
                sales, Instant.now());
        // QuoteRequestAnswersListener.on(QuoteDrawnFromRequest)
        Listener answer = () -> answers.cardsOf(drawn).forEach(found -> answers.answerCard(drawn, found));
        // ChatCardListener.on(DesignProjectQuoteRequestClosed)
        Listener refresh = () -> documentCards.projectQuoteRequestClosed(requestId);
        if (answerFirst) {
            atTheSameMoment(conversation, answer, refresh);
        } else {
            atTheSameMoment(conversation, refresh, answer);
        }
        return quote;
    }

    private void assertAnswered(UUID quote) throws Exception {
        assertThat(card().get("card_state")).isEqualTo("ACTED");
        JsonNode payload = payload();
        assertThat(payload.path("quoteId").asText()).as("the refresh keeps the quote the answer put on the card")
                .isEqualTo(quote.toString());
        assertThat(payload.path("quoteNumber").asText()).isEqualTo("QT-CUNG-LUC");
        assertThat(payload.path("status").asText()).isEqualTo("CLOSED");
        assertThat(payload.path("outcome").asText()).isEqualTo("QUOTED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation_context WHERE conversation_id = ? AND"
                + " quote_id = ?", Long.class, card().get("conversation_id"), quote)).isEqualTo(1L);
    }

    // ---- the meeting

    @FunctionalInterface
    private interface Listener {
        void run() throws Exception;
    }

    /**
     * Runs the listeners on a thread each while this test holds {@code conversation}'s row: started in order, each
     * only once the one before waits for the row, and the row let go once all of them wait - so each has read
     * whatever it reads before the lock, and they take it in that order. A listener's failure fails the test.
     */
    private void atTheSameMoment(UUID conversation, Listener... listeners) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(listeners.length);
        List<Future<Void>> runs = new ArrayList<>();
        List<Thread> threads = new CopyOnWriteArrayList<>();
        try {
            tx.executeWithoutResult(held -> {
                jdbc.queryForObject("SELECT id FROM chat.conversation WHERE id = ? FOR UPDATE", UUID.class,
                        conversation);
                for (Listener listener : listeners) {
                    runs.add(pool.submit(() -> {
                        threads.add(Thread.currentThread());
                        listener.run();
                        return null;
                    }));
                    awaitWaiting(runs, threads);
                }
            });
            for (Future<Void> run : runs) {
                run.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Until every listener started so far waits for the row this transaction holds: its thread is inside
     * {@link ConversationWriter#lock} - which cannot return while the row is held - and the database has that many
     * sessions queued behind this one. Shorter than the statement timeout a waiting listener runs under (10 s).
     */
    private void awaitWaiting(List<Future<Void>> runs, List<Thread> threads) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (runs.stream().anyMatch(Future::isDone)) {
                // It failed, or never took the lock: its Future says which, once the row is let go.
                return;
            }
            if (threads.size() == runs.size() && threads.stream().allMatch(this::insideTheLock)
                    && waitingForThisTransaction() >= runs.size()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
        StringBuilder seen = new StringBuilder();
        for (Thread thread : threads) {
            seen.append('\n').append(thread.getName()).append(' ').append(thread.getState());
            for (StackTraceElement frame : thread.getStackTrace()) {
                if (frame.getClassName().startsWith("com.stockflow") || frame.getClassName().contains("hikari")) {
                    seen.append("\n    at ").append(frame);
                }
            }
        }
        seen.append('\n').append(jdbc.queryForList("""
                SELECT l.pid, l.locktype, l.mode, pg_blocking_pids(l.pid)::text AS blocked_by
                  FROM pg_locks l WHERE NOT l.granted"""));
        throw new AssertionError(runs.size() + " listener(s) never waited for the conversation together:" + seen);
    }

    private boolean insideTheLock(Thread thread) {
        for (StackTraceElement frame : thread.getStackTrace()) {
            if (frame.getClassName().equals(ConversationWriter.class.getName())
                    && frame.getMethodName().equals("lock")) {
                return true;
            }
        }
        return false;
    }

    /**
     * How many sessions wait for a lock this transaction holds, or for one such a session holds: the row's queue. Read
     * from {@code pg_locks}, which is the lock manager as it is now; {@code pg_stat_activity} is a snapshot taken once
     * per transaction, and this transaction would never see a session the pool opened after its first look.
     */
    private int waitingForThisTransaction() {
        return jdbc.queryForObject("""
                WITH RECURSIVE waiting(pid) AS (
                    SELECT l.pid FROM pg_locks l
                     WHERE NOT l.granted AND pg_backend_pid() = ANY (pg_blocking_pids(l.pid))
                  UNION
                    SELECT l.pid FROM pg_locks l JOIN waiting w
                        ON NOT l.granted AND w.pid = ANY (pg_blocking_pids(l.pid)))
                SELECT count(*) FROM waiting""", Integer.class);
    }

    // ---- fixtures

    /** The request as the design module answers it from now on: one line, the design in {@code designStatus}. */
    private void requestIs(String status, String designStatus, String sku) {
        when(quoteRequests.projectRequest(requestId)).thenReturn(Optional.of(new QuoteRequests.ProjectRequest(requestId,
                project, "Du an cung luc", customer, LocalDate.now().plusDays(30), Instant.parse("2026-12-16T02:00:00Z"),
                status, List.of(new QuoteRequests.ProjectLine(design, "Coc logo xanh", designStatus, sku, 40)))));
    }

    private Map<String, Object> card() {
        return jdbc.queryForMap("SELECT id, conversation_id, card_state, version FROM chat.message WHERE card_kind ="
                + " 'QUOTE_REQUEST' AND card_payload ->> 'requestId' = ?", requestId.toString());
    }

    private JsonNode payload() throws Exception {
        return json.readTree(jdbc.queryForObject("SELECT card_payload::text FROM chat.message WHERE card_kind ="
                + " 'QUOTE_REQUEST' AND card_payload ->> 'requestId' = ?", String.class, requestId.toString()));
    }

    private UUID quote() {
        UUID quote = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, revision, valid_until,
                    version, created_at, project_id)
                VALUES (?, ?, ?, ?, 'DRAFT', 1, NOW() + interval '7 days', 0, NOW(), ?)""", quote,
                "QT-CL-" + quote.toString().substring(24), UUID.randomUUID(), customer, project));
        return quote;
    }
}
