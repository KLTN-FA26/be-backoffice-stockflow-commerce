package com.stockflow.chat;

import com.stockflow.chat.internal.service.DocumentCards;
import com.stockflow.common.id.Identifiers;
import com.stockflow.order.api.AfterSalesCards;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * One card per document under concurrency (CHAT-HOP-DONG D11; the review of 2026-12-03): two events about the same
 * document, handled at once in two transactions - two listeners of one publishing transaction - post one card, and the
 * customer having no open conversation, open one conversation for it. The {@code chat-card:<kind>:<documentId>}
 * advisory lock serialises them.
 */
@SecuredIntegrationTest
class ChatCardConcurrencyIntegrationTest {

    @Autowired DocumentCards documentCards;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @MockitoBean AfterSalesCards afterSales;

    @Test
    @DisplayName("two events about one cancellation request at once: one card, one conversation")
    void twoEventsAtOncePostOneCard() throws Exception {
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID order = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount,
                    currency, placed_at, version, created_at, hold_reason)
                VALUES (?, ?, ?, ?, 'ON_HOLD', 1000, 'VND', NOW(), 0, NOW(), 'CREDIT')""", order,
                "SO-20991231-%06d".formatted(ThreadLocalRandom.current().nextInt(1_000_000)), customer,
                UUID.randomUUID()));
        UUID request = Identifiers.newId();
        when(afterSales.cancellation(request)).thenReturn(Optional.of(new AfterSalesCards.CancellationCard(request,
                order, "SO-1", customer, "PENDING", "CUSTOMER_REQUEST", Instant.parse("2026-12-03T03:00:00Z"), null,
                null, null, "VND")));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> runs = List.of(
                    pool.submit(() -> {
                        start.await();
                        documentCards.cancellationChanged(request);
                        return null;
                    }),
                    pool.submit(() -> {
                        start.await();
                        documentCards.cancellationChanged(request);
                        return null;
                    }));
            start.countDown();
            for (Future<?> run : runs) {
                run.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.message WHERE card_kind = 'CANCELLATION_REQUEST' AND"
                + " card_payload ->> 'requestId' = ?", Long.class, request.toString())).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat.conversation WHERE customer_id = ?", Long.class,
                customer)).isOne();
    }
}
