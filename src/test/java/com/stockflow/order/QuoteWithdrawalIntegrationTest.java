package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.QuoteShippingFeeEstimateService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.QuoteProjects;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import com.stockflow.support.SendableQuotes;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Sales take a sent quote back (flow audit 2026-12-03 §5, decision Q4, V20270301000200): SENT -> DRAFT as the next
 * revision, with a reason the customer reads beside the offer last sent; the customer cannot answer it meanwhile; Sales
 * revise and send it again with a new shipping budget; only whoever may act for the customer takes it back (14 BR-25).
 */
@IntegrationTest
@Import(PostgresContainer.class)
class QuoteWithdrawalIntegrationTest {

    @Autowired Quotes quotes;
    @Autowired QuoteShippingFeeEstimateService budgets;
    @Autowired CustomerService customers;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private SendableQuotes sendable;
    private CurrentUser owner;
    private CurrentUser other;
    private CurrentUser portal;
    private UUID customer;
    private String sku;

    @BeforeEach
    void anOwnedCustomerWithItsSku() {
        sendable = new SendableQuotes(quotes, budgets, customers, jdbc, tx, entityManager);
        SalesOwners owners = new SalesOwners(context);
        owner = SalesOwners.caller(owners.salesperson(), Role.SALES_STAFF);
        other = SalesOwners.caller(owners.salesperson(), Role.SALES_STAFF);
        // A customer of its own portal user: the customer is read back from the user signed in.
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        customer = com.stockflow.common.id.Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Thu hoi', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customer, portalUser, "withdrawal-" + customer + "@example.com"));
        owners.own(customer, owner.userId());
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
    }

    private Quotes.QuoteView sent(int cartons) {
        Quotes.QuoteView drafted = quotes.create(owner, QuoteProjects.create(jdbc, UUID.randomUUID(), customer,
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, cartons,
                        List.of(new Quotes.Tier(1, new BigDecimal("3000"))))))));
        return sendable.send(owner, drafted.id(), drafted.version());
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    private int sentSnapshots(UUID quote) {
        return jdbc.queryForObject("SELECT count(*) FROM ordering.quote_shipping_estimate WHERE quote_id = ? "
                + "AND kind = 'SENT'", Integer.class, quote);
    }

    @Test
    @DisplayName("taken back, the quote is the next revision's draft; the customer reads the offer sent with Sales' "
            + "reason and cannot answer it; revised and sent again, it carries a new shipping budget")
    void salesTakeASentQuoteBackAndSendItAgain() {
        Quotes.QuoteView sent = sent(20);
        assertThat(sentSnapshots(sent.id())).isEqualTo(1);

        assertThat(code(catchThrowable(() -> quotes.withdraw(other, sent.id(), sent.version(), "Sai gia"))))
                .as("14 BR-25: someone else's customer").isEqualTo(ErrorCode.CUSTOMER_OWNED_BY_OTHER_SALES);
        assertThat(code(catchThrowable(() -> quotes.withdraw(portal, sent.id(), sent.version(), "Sai gia"))))
                .isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(code(catchThrowable(() -> quotes.withdraw(owner, sent.id(), sent.version(), " "))))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        Quotes.QuoteView withdrawn = quotes.withdraw(owner, sent.id(), sent.version(), "Sai đơn giá thùng");
        assertThat(withdrawn.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(withdrawn.revision()).isEqualTo(2);
        assertThat(withdrawn.revising()).isTrue();
        assertThat(withdrawn.revisionCause()).isEqualTo("SALES_WITHDRAWN");
        assertThat(withdrawn.revisionNote()).isEqualTo("Sai đơn giá thùng");
        assertThat(jdbc.queryForMap("""
                SELECT from_status, to_status, reason FROM ordering.quote_status_history
                 WHERE quote_id = ? ORDER BY changed_at DESC, id DESC LIMIT 1""", sent.id()))
                .containsEntry("from_status", "SENT").containsEntry("to_status", "DRAFT")
                .containsEntry("reason", "Sai đơn giá thùng");

        Quotes.QuoteView seen = quotes.get(portal, sent.id());
        assertThat(seen.revision()).as("the offer last sent").isEqualTo(1);
        assertThat(seen.lines()).singleElement().satisfies(line -> assertThat(line.cartons()).isEqualTo(20));
        assertThat(seen.revising()).isTrue();
        assertThat(seen.revisionCause()).isEqualTo("SALES_WITHDRAWN");
        assertThat(seen.revisionNote()).isEqualTo("Sai đơn giá thùng");
        assertThat(seen.customerFeedback()).as("the customer asked nothing this time").isNull();
        assertThat(code(catchThrowable(() -> quotes.accept(portal, sent.id(),
                new Quotes.Acceptance(seen.version(), Map.of()))))).isEqualTo(ErrorCode.QUOTE_BEING_REVISED);
        assertThat(code(catchThrowable(() -> quotes.withdraw(owner, sent.id(), withdrawn.version(), "Lan nua"))))
                .as("a draft is not taken back").isEqualTo(ErrorCode.INVALID_QUOTE_TRANSITION);

        Quotes.QuoteView revised = quotes.edit(owner, sent.id(), withdrawn.version(), new Quotes.Draft(
                Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 25,
                        List.of(new Quotes.Tier(1, new BigDecimal("2900")))))));
        Quotes.QuoteView again = sendable.send(owner, revised.id(), revised.version());
        assertThat(again.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(again.revision()).isEqualTo(2);
        assertThat(again.revising()).isFalse();
        assertThat(again.revisionCause()).isNull();
        assertThat(sentSnapshots(sent.id())).as("a new budget kept for the new revision").isEqualTo(2);
        Quotes.QuoteView accepted = quotes.accept(portal, sent.id(), new Quotes.Acceptance(
                quotes.get(portal, sent.id()).version(), Map.of()));
        assertThat(accepted.status()).isEqualTo(QuoteStatus.ACCEPTED);
    }

    @Test
    @DisplayName("a quote past its validity is not taken back: it has expired")
    void anExpiredQuoteIsNotTakenBack() {
        Quotes.QuoteView sent = sent(20);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE ordering.quote SET valid_until = NOW() - interval '1 minute', "
                + "created_at = NOW() - interval '2 days' WHERE id = ?", sent.id()));
        long version = jdbc.queryForObject("SELECT version FROM ordering.quote WHERE id = ?", Long.class, sent.id());
        assertThat(code(catchThrowable(() -> quotes.withdraw(owner, sent.id(), version, "Sai gia"))))
                .isEqualTo(ErrorCode.QUOTE_EXPIRED);
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.quote WHERE id = ?", String.class, sent.id()))
                .isEqualTo("SENT");
    }
}
