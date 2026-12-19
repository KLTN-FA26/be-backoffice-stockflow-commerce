package com.stockflow.reporting;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.SalesOwnerChangeReason;
import com.stockflow.customer.api.AssignSalesOwnerCommand;
import com.stockflow.customer.api.CustomerSalesOwner;
import com.stockflow.customer.api.SalesOwnership;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.MarginPolicyService;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.product.internal.service.PrintProductTypeService;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SendableQuotes;
import jakarta.persistence.EntityManager;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The quotes the margin report tests read, made through the real flow: customers owned by a salesperson, their SKUs,
 * quotes drawn from a pricing request costed for them (quote rework 18/12, ADR-0022: one cost per line, freight
 * included) with a SKU margin override of 20 % / 50 % on each of its sheets (so the bands are known: floor =
 * ceil(cost x 1.2), suggested = cost x 1.5 rounded up to the policy's step), sent, approved below the floor by a Sales
 * Manager, accepted and converted. A SKU's cost is given as the breaks of before ({@code {minCartons, unitCost}}): a
 * request costs each line at the break its cartons fall in. Nothing is written into another module's tables but what
 * the support fixtures write for any test (users, customers, SKUs, pricing requests and their sheets).
 */
final class MarginQuotes {

    static final BigDecimal MIN = new BigDecimal("20");
    static final BigDecimal TARGET = new BigDecimal("50");

    private final ApplicationContext context;
    private final Quotes quotes;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EntityManager entityManager;
    private final com.stockflow.support.DrawnQuotes drawn;
    private final Map<String, long[][]> costs = new java.util.HashMap<>();
    private final Map<String, BigDecimal[]> policies = new java.util.HashMap<>();
    final CurrentUser manager;

    MarginQuotes(ApplicationContext context) {
        this.context = context;
        this.quotes = context.getBean(Quotes.class);
        this.jdbc = context.getBean(JdbcTemplate.class);
        this.tx = context.getBean(TransactionTemplate.class);
        this.entityManager = context.getBean(EntityManager.class);
        this.drawn = context.getBean(com.stockflow.support.DrawnQuotes.class);
        this.manager = staff(Role.SALES_MANAGER);
    }

    /** A customer, its portal account and its Sales owner. */
    record Customer(UUID id, CurrentUser portal, CurrentUser sales) {
    }

    /** A back-office user holding {@code role}, as an account with that role row. */
    CurrentUser staff(Role role) {
        UUID id = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO identity.user_role (id, user_id, role_id, version, "
                + "created_at) SELECT gen_random_uuid(), ?, id, 0, NOW() FROM identity.app_role WHERE code = ?", id,
                role.name()));
        return new CurrentUser(id, role.name().toLowerCase() + "-" + id, Set.of(role), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
    }

    /** A customer owned by {@code sales} (through {@code customer :: api}, as a manager assigns one). */
    Customer customer(CurrentUser sales, String name) {
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                    VALUES (?, ?, ?, ?, '0901234567', 'ACTIVE', 0, NOW())""",
                    id, portalUser, name, "margin-" + id + "@example.com");
            jdbc.update("""
                    INSERT INTO customer.customer_legal_profile (id, customer_id, registered_address,
                        representative_name, representative_title, version, created_at)
                    VALUES (?, ?, '12 Nguyen Hue, TP HCM', 'Le Van D', 'Director', 0, NOW())""",
                    Identifiers.newId(), id);
            jdbc.update("""
                    INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                        approved_at)
                    VALUES (?, ?, 100000000, 30, ?, NOW())""", Identifiers.newId(), id, accountant);
        });
        SalesOwnership ownership = context.getBean(SalesOwnership.class);
        CustomerSalesOwner current = ownership.ownerOf(id).orElseThrow();
        tx.executeWithoutResult(s -> ownership.assign(new AssignSalesOwnerCommand(id, sales.userId(),
                SalesOwnerChangeReason.OTHER, "margin report test", false, current.version(), null)));
        return new Customer(id, new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(),
                DataScope.ALL, Set.of(), Set.of()), sales);
    }

    /** A SKU issued to the customer, the cost its requests will be given ({@code {minCartons, unitCost}} each). */
    CustomerSkuRows.Issued sku(Customer customer, int perCarton, long[][] costBreaks) {
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customer.id(), perCarton);
        costs.put(issued.sku(), costBreaks);
        return issued;
    }

    /**
     * A new cost of {@code sku} for the requests drawn from now on, and a sheet of it in force today (a request of its
     * own, its first break) with the 20/50 override; that sheet's id.
     */
    UUID cost(String sku, long[][] costBreaks) {
        costs.put(sku, costBreaks);
        UUID accountant = tx.execute(s -> ReferenceRows.user(entityManager));
        LocalDate today = LocalDate.now(com.stockflow.common.domain.BusinessCalendar.ZONE);
        UUID sheet = CostSheetRows.sheet(jdbc, tx, sku, accountant, today, today.plusYears(1),
                new long[][] {{1, costBreaks[0][1]}});
        policy(sheet, MIN, TARGET);
        return sheet;
    }

    /** The unit cost of {@code sku} at {@code cartons}: the break they fall in. */
    private long costAt(String sku, int cartons) {
        long cost = costs.get(sku)[0][1];
        for (long[] b : costs.get(sku)) {
            if (b[0] <= cartons) {
                cost = b[1];
            }
        }
        return cost;
    }

    /** The 20/50 override (or the one {@link #policyOf} set) on every sheet of the request quote {@code quoteId} has. */
    void banded(UUID quoteId) {
        jdbc.query("""
                SELECT s.id, s.sku FROM ordering.sku_cost_sheet s
                  JOIN ordering.quote q ON q.pricing_request_id = s.pricing_request_id
                 WHERE q.id = ? AND s.status = 'ACTIVE'""", (java.sql.ResultSet rs) -> {
            BigDecimal[] pair = policies.getOrDefault(rs.getString(2), new BigDecimal[] {MIN, TARGET});
            policy(rs.getObject(1, UUID.class), pair[0], pair[1]);
        }, quoteId);
    }

    /** The override the sheets of {@code sku} take in the requests drawn from now on. */
    void policyOf(String sku, BigDecimal min, BigDecimal target) {
        policies.put(sku, new BigDecimal[] {min, target});
    }

    /** The SKU override of {@code sheet} set to {@code min} / {@code target}, as the Sales Manager does. */
    void policy(UUID sheet, BigDecimal min, BigDecimal target) {
        Long version = jdbc.query("SELECT version FROM ordering.sku_margin_override WHERE cost_sheet_id = ?",
                (rs, i) -> rs.getLong(1), sheet).stream().findFirst().orElse(null);
        context.getBean(MarginPolicyService.class).putOverride(sheet, new MarginPolicyService.PutOverrideCommand(
                version, min, target, Map.of(), "Bien cua bai kiem thu", null), manager.userId());
    }

    /** The print product type {@code code} given to the SKU's variant by hand, as the catalogue manager does. */
    UUID typed(CustomerSkuRows.Issued sku, String code) {
        UUID type = jdbc.queryForObject("SELECT id FROM product.print_product_types WHERE code = ?", UUID.class, code);
        context.getBean(PrintProductTypeService.class).chooseType(sku.sourceVariantId(), type, null, "margin test",
                manager.userId());
        return type;
    }

    /** One line of a draft: its cartons and its breaks ({@code {minCartons, unitPrice}} each). */
    static Quotes.Line line(String sku, int cartons, long[][] tiers) {
        List<Quotes.Tier> list = new java.util.ArrayList<>();
        for (long[] t : tiers) {
            list.add(new Quotes.Tier((int) t[0], BigDecimal.valueOf(t[1])));
        }
        return new Quotes.Line(sku, cartons, list);
    }

    /** A quote of these lines drawn up by the customer's owner and sent at once (at or above the floor). */
    Quotes.QuoteView sent(Customer customer, Quotes.Line... lines) {
        Quotes.QuoteView drafted = drafted(customer, lines);
        Quotes.QuoteView sent = sendable().send(customer.sales(), drafted.id(), drafted.version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        return sent;
    }

    /** A quote below the floor: sent, waiting, then approved by the manager with {@code note}. */
    Quotes.QuoteView approved(Customer customer, String note, Quotes.Line... lines) {
        Quotes.QuoteView drafted = drafted(customer, lines);
        Quotes.QuoteView waiting = sendable().send(customer.sales(), drafted.id(), drafted.version());
        assertThat(waiting.priceReviewPending()).isTrue();
        Quotes.QuoteView approved = quotes.approvePrice(manager, waiting.id(), waiting.version(), note, true);
        assertThat(approved.status()).isEqualTo(QuoteStatus.SENT);
        return approved;
    }

    /** The sent quote accepted as offered by the customer, then converted by Sales; the order's id. */
    UUID converted(Customer customer, Quotes.QuoteView sent) {
        Quotes.QuoteView accepted = acceptedAsSent(customer, sent);
        Quotes.QuoteView done = quotes.convert(customer.sales(), accepted.id(), new Quotes.Conversion(
                accepted.version(), null, null));
        return done.convertedOrder().orderId();
    }

    /** {@code quote} sent if it is a draft, then accepted by the customer as it was offered. */
    Quotes.QuoteView acceptedAsSent(Customer customer, Quotes.QuoteView quote) {
        Quotes.QuoteView sent = quote;
        if (quote.status() == QuoteStatus.DRAFT) {
            sent = quotes.send(customer.sales(), quote.id(), quotes.get(customer.sales(), quote.id()).version());
        }
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        Quotes.QuoteView seen = quotes.get(customer.portal(), sent.id());
        Map<UUID, Integer> as = new LinkedHashMap<>();
        seen.lines().forEach(line -> as.put(line.id(), line.cartons()));
        return quotes.accept(customer.portal(), sent.id(), new Quotes.Acceptance(seen.version(), as));
    }

    /** A quote of these lines drawn from a request costed at each line's break, its sheets banded 20/50. */
    Quotes.QuoteView drafted(Customer customer, Quotes.Line... lines) {
        Map<String, Long> unitCosts = new LinkedHashMap<>();
        for (Quotes.Line line : lines) {
            unitCosts.put(line.sku(), costAt(line.sku(), line.cartons()));
        }
        Quotes.QuoteView quote = drawn.create(customer.sales(), customer.id(), new Quotes.Draft(
                Instant.now().plus(7, ChronoUnit.DAYS), null, List.of(lines)), unitCosts);
        banded(quote.id());
        return quotes.get(customer.sales(), quote.id());
    }

    /**
     * The supplement of the order {@code base} became (D16): {@code asked} lines added or changed, costed at their
     * break, the sheets banded 20/50, {@code removed} order lines taken off; a DRAFT.
     */
    Quotes.QuoteView supplement(Customer customer, Quotes.QuoteView base, List<Quotes.Line> asked,
                                List<UUID> removed) {
        Map<String, Long> unitCosts = new LinkedHashMap<>();
        for (Quotes.Line line : asked) {
            unitCosts.put(line.sku(), costAt(line.sku(), line.cartons()));
        }
        Quotes.QuoteView supplement = drawn.supplement(customer.sales(), base.id(), asked, removed, List.of(),
                unitCosts);
        banded(supplement.id());
        return quotes.get(customer.sales(), supplement.id());
    }

    SendableQuotes sendable() {
        return new SendableQuotes(quotes);
    }
}
