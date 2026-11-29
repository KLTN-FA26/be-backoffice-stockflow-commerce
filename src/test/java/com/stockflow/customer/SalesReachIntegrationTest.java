package com.stockflow.customer;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.customer.api.SalesOwnership;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.customer.api.SalesReach.Reach;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesOwners;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.hibernate.SessionEventListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SalesReach} against the real context and database (role screens §B5): the customers a staff member acts for,
 * as sets, must answer exactly what {@link SalesOwnership#mayActFor} answers one customer at a time - a list built on
 * the sets that disagreed with the detail behind it would show a customer it then refuses, or hide one it would open.
 *
 * <p>The database is shared with every other integration test: each test makes its own accounts and customers, and
 * checks only those (the sets also hold every other unowned customer, which is right).</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
class SalesReachIntegrationTest {

    @Autowired SalesReach reach;
    @Autowired SalesOwnership ownership;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired PlatformTransactionManager transactions;
    @Autowired EntityManager entityManager;
    @Autowired Clock clock;

    private SalesOwners people;

    @BeforeEach
    void setUp() {
        people = new SalesOwners(context);
    }

    @Test
    @DisplayName("BR-S12 owner: the customers assigned to a working salesperson are owned, and responsible")
    void anOwnerOwnsTheirCustomers() {
        UUID owner = people.salesperson();
        UUID customer = customerOwnedBy(owner);

        Reach mine = reach.reachOf(owner, today());

        assertThat(mine.everyCustomer()).isFalse();
        assertThat(mine.owned()).contains(customer);
        assertThat(mine.covered()).doesNotContain(customer);
        assertThat(mine.unowned()).doesNotContain(customer);
        assertThat(mine.responsible()).contains(customer);
        assertThat(mine.actingFor()).contains(customer);
        assertThat(mine.mayActFor(customer)).isTrue();
    }

    @Test
    @DisplayName("BR-S07 cover in force: the stand-in acts for the absent owner's customers, and answers for them")
    void aCoverInForceCoversTheOwnersCustomers() {
        UUID owner = people.salesperson();
        UUID standIn = people.salesperson();
        UUID customer = customerOwnedBy(owner);
        people.cover(owner, standIn, today());

        Reach covering = reach.reachOf(standIn, today());

        assertThat(covering.covered()).contains(customer);
        assertThat(covering.owned()).doesNotContain(customer);
        assertThat(covering.responsible()).contains(customer);
        assertThat(covering.mayActFor(customer)).isTrue();
        assertThat(reach.reachOf(owner, today()).owned()).as("the absent owner still owns it").contains(customer);
    }

    @Test
    @DisplayName("BR-S07 cover after its last day: the stand-in no longer acts for the owner's customers; a null day is "
            + "today")
    void aCoverAfterItsLastDayCoversNothing() {
        UUID owner = people.salesperson();
        UUID standIn = people.salesperson();
        UUID customer = customerOwnedBy(owner);
        people.cover(owner, standIn, today());
        LocalDate afterTheCover = today().plusDays(2);

        Reach after = reach.reachOf(standIn, afterTheCover);

        assertThat(after.day()).isEqualTo(afterTheCover);
        assertThat(after.covered()).doesNotContain(customer);
        assertThat(after.mayActFor(customer)).isFalse();
        assertThat(ownership.mayActFor(standIn, customer, afterTheCover)).isFalse();
        Reach today = reach.reachOf(standIn, null);
        assertThat(today.day()).isEqualTo(today());
        assertThat(today.covered()).contains(customer);
    }

    @Test
    @DisplayName("BR-S12 unowned: never assigned, waiting for an owner, owner locked, owner no longer SALES_STAFF - "
            + "anyone acts for them, nobody answers for them")
    void customersWithNoWorkingOwnerAreUnowned() {
        UUID other = people.salesperson();
        UUID unassigned = customer();
        UUID waiting = customerOwnedBy(people.salesperson());
        write("UPDATE customer.customer SET sales_owner_state = 'NEEDS_ASSIGNMENT' WHERE id = ?", waiting);
        UUID locked = people.salesperson();
        UUID ofLocked = customerOwnedBy(locked);
        people.lock(locked);
        UUID demoted = people.salesperson();
        UUID ofDemoted = customerOwnedBy(demoted);
        write("""
                DELETE FROM identity.user_role WHERE user_id = ?
                   AND role_id = (SELECT id FROM identity.app_role WHERE code = 'SALES_STAFF')""", demoted);

        Reach anyone = reach.reachOf(other, today());

        assertThat(anyone.unowned()).contains(unassigned, waiting, ofLocked, ofDemoted);
        assertThat(anyone.responsible()).doesNotContain(unassigned, waiting, ofLocked, ofDemoted);
        assertThat(reach.reachOf(demoted, today()).owned()).as("an owner who is not a salesperson owns nothing")
                .doesNotContain(ofDemoted);
        assertThat(reach.reachOf(demoted, today()).mayActFor(ofDemoted)).as("but may still act for it, as anyone")
                .isTrue();
    }

    @Test
    @DisplayName("BR-S12 another salesperson's customer is in none of the sets")
    void anotherSalespersonsCustomerIsNotReached() {
        UUID owner = people.salesperson();
        UUID other = people.salesperson();
        UUID customer = customerOwnedBy(owner);

        Reach theirs = reach.reachOf(other, today());

        assertThat(theirs.actingFor()).doesNotContain(customer);
        assertThat(theirs.mayActFor(customer)).isFalse();
    }

    @Test
    @DisplayName("A manager (customer-sales-owners:UPDATE) acts for every customer; one who owns or covers none answers "
            + "for none in particular")
    void aManagerReachesEveryCustomer() {
        UUID manager = people.account("SALES_MANAGER");
        UUID customer = customerOwnedBy(people.salesperson());

        Reach all = reach.reachOf(manager, today());

        assertThat(all.everyCustomer()).isTrue();
        assertThat(all.owned()).isEmpty();
        assertThat(all.covered()).isEmpty();
        assertThat(all.unowned()).isEmpty();
        assertThat(all.responsible()).isEmpty();
        assertThat(all.mayActFor(customer)).isTrue();
        assertThat(all.mayActFor(null)).isFalse();
    }

    /**
     * Review BN-3 (QUYET-DINH B4, B7): a user holding SALES_STAFF and SALES_MANAGER may be made an owner or a cover; their
     * "mine" is then their own customers, not nothing, while they still act for every customer.
     */
    @Test
    @DisplayName("A salesperson who is also a manager owns and covers their customers: responsible is theirs, and they "
            + "still act for every customer; no customer is listed as unowned")
    void aManagerWhoAlsoSellsHasAMine() {
        UUID sellingManager = people.salesperson();
        people.grant(sellingManager, "SALES_MANAGER");
        UUID absent = people.salesperson();
        UUID mine = customerOwnedBy(sellingManager);
        UUID coveredOne = customerOwnedBy(absent);
        UUID someoneElses = customerOwnedBy(people.salesperson());
        UUID nobodys = customer();
        people.cover(absent, sellingManager, today());

        Reach theirs = reach.reachOf(sellingManager, today());

        assertThat(theirs.everyCustomer()).isTrue();
        assertThat(theirs.owned()).containsExactly(mine);
        assertThat(theirs.covered()).containsExactly(coveredOne);
        assertThat(theirs.unowned()).isEmpty();
        assertThat(theirs.responsible()).containsExactlyInAnyOrder(mine, coveredOne);
        assertThat(theirs.mayActFor(someoneElses)).isTrue();
        assertThat(theirs.mayActFor(nobodys)).isTrue();
        assertThat(ownership.mayActFor(sellingManager, someoneElses, today())).isTrue();
    }

    @Test
    @DisplayName("A null user acts for nobody")
    void aNullUserReachesNobody() {
        Reach nobody = reach.reachOf(null, today());

        assertThat(nobody.userId()).isNull();
        assertThat(nobody.everyCustomer()).isFalse();
        assertThat(nobody.actingFor()).isEmpty();
        assertThat(nobody.mayActFor(customer())).isFalse();
    }

    @Test
    @DisplayName("Property: for every demo customer and every demo staff account, and the people of this test, "
            + "reach.mayActFor(c) == SalesOwnership.mayActFor(u, c, day)")
    void theSetsAnswerExactlyWhatMayActForAnswers() {
        UUID owner = people.salesperson();
        UUID standIn = people.salesperson();
        UUID other = people.salesperson();
        UUID gone = people.salesperson();
        UUID manager = people.account("SALES_MANAGER");
        UUID accountant = people.account("ACCOUNTANT");
        List<UUID> mine = List.of(customerOwnedBy(owner), customerOwnedBy(owner), customerOwnedBy(gone), customer(),
                customerOwnedBy(other));
        people.cover(owner, standIn, today());
        people.lock(gone);
        LocalDate[] days = {today(), today().plusDays(3)};

        List<String> disagreements = snapshot().execute(status -> {
            List<UUID> users = new ArrayList<>(jdbc.queryForList("""
                    SELECT u.id FROM identity.app_user u
                     WHERE u.created_by = 'flyway'
                       AND NOT EXISTS (SELECT 1 FROM identity.user_role ur JOIN identity.app_role r ON r.id = ur.role_id
                                        WHERE ur.user_id = u.id AND r.code = 'CUSTOMER')""", UUID.class));
            users.addAll(List.of(owner, standIn, other, gone, manager, accountant));
            Set<UUID> customers = new LinkedHashSet<>(jdbc.queryForList(
                    "SELECT id FROM customer.customer WHERE created_by = 'flyway'", UUID.class));
            customers.addAll(mine);
            assertThat(users).hasSizeGreaterThan(6);
            assertThat(customers).hasSizeGreaterThan(mine.size());

            List<String> found = new ArrayList<>();
            for (LocalDate day : days) {
                for (UUID user : users) {
                    Reach sets = reach.reachOf(user, day);
                    for (UUID customer : customers) {
                        boolean expected = ownership.mayActFor(user, customer, day);
                        if (sets.mayActFor(customer) != expected) {
                            found.add("user %s, customer %s, %s: mayActFor %s".formatted(user, customer, day,
                                    expected));
                        }
                    }
                }
            }
            return found;
        });

        assertThat(disagreements).isEmpty();
    }

    @Test
    @DisplayName("At most five statements whatever the number of customers, for a manager too")
    void fiveStatementsAtMost() {
        UUID owner = people.salesperson();
        UUID standIn = people.salesperson();
        UUID covered = people.salesperson();
        UUID gone = people.salesperson();
        for (int i = 0; i < 6; i++) {
            customerOwnedBy(standIn);
            customerOwnedBy(covered);
            customerOwnedBy(gone);
            customer();
        }
        customerOwnedBy(owner);
        people.cover(covered, standIn, today());
        people.lock(gone);
        UUID manager = people.account("SALES_MANAGER");

        long forTheStandIn = statements(standIn);
        long forTheOwner = statements(owner);
        long forTheManager = statements(manager);

        assertThat(forTheStandIn).as("permission, owners, covers, accounts, customers").isLessThanOrEqualTo(5);
        assertThat(forTheOwner).isLessThanOrEqualTo(5);
        assertThat(forTheManager).as("a manager's own and covered customers are worked out too (BN-3)")
                .isLessThanOrEqualTo(5);
    }

    // ---------------------------------------------------------------------------------------------------------------

    private UUID customer() {
        return tx.execute(status -> ReferenceRows.customer(entityManager));
    }

    private UUID customerOwnedBy(UUID owner) {
        UUID customer = customer();
        people.own(customer, owner);
        return customer;
    }

    /** Hikari runs without auto-commit: a write outside a transaction would be rolled back. */
    private void write(String sql, Object... values) {
        tx.executeWithoutResult(status -> jdbc.update(sql, values));
    }

    private LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }

    /**
     * One snapshot for both sides of the comparison: the database is shared, and an owner another test class changes
     * between the two reads would otherwise read as a disagreement.
     */
    private TransactionTemplate snapshot() {
        TransactionTemplate snapshot = new TransactionTemplate(transactions);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
        return snapshot;
    }

    /**
     * The statements one call prepares, counted on its own session only (as SalesOwnershipIntegrationTest counts
     * ResponsibleSales): the session factory's statistics would count the async listeners the setup's owner changes
     * leave running.
     */
    private long statements(UUID userId) {
        return tx.execute(status -> {
            AtomicLong prepared = new AtomicLong();
            entityManager.unwrap(Session.class).addEventListeners(new SessionEventListener() {
                @Override
                public void jdbcPrepareStatementStart() {
                    prepared.incrementAndGet();
                }
            });
            reach.reachOf(userId, today());
            status.setRollbackOnly();
            return prepared.get();
        });
    }
}
