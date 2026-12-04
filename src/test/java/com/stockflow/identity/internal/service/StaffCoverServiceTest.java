package com.stockflow.identity.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.identity.api.StaffCovers;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.SalesOwners;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link StaffCovers#coveredOwners} against the database: exactly {@link StaffCovers#activeCovers} read the other way
 * (role screens §B5), so "the customers I cover for" and "who covers for this customer" can never disagree - the days
 * of the cover, its status, and the stand-in still an ACTIVE salesperson.
 */
@IntegrationTest
@Import(PostgresContainer.class)
class StaffCoverServiceTest {

    @Autowired StaffCovers covers;
    @Autowired StaffCoverService coverService;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired Clock clock;

    private SalesOwners people;

    @BeforeEach
    void setUp() {
        people = new SalesOwners(context);
    }

    @Test
    @DisplayName("coveredOwners is the reverse of activeCovers, day by day: before, during and after a cover")
    void coveredOwnersIsTheReverseOfActiveCovers() {
        UUID standIn = people.salesperson();
        UUID first = people.salesperson();
        UUID second = people.salesperson();
        UUID notCovered = people.salesperson();
        people.cover(first, standIn, today());
        people.cover(second, standIn, today().plusDays(1));

        for (LocalDate day : List.of(today().minusDays(1), today(), today().plusDays(1), today().plusDays(2),
                today().plusDays(3))) {
            Set<UUID> reversed = covers.activeCovers(List.of(first, second, notCovered), day).values().stream()
                    .filter(cover -> cover.coverUserId().equals(standIn)).map(StaffCovers.ActiveCover::userId)
                    .collect(java.util.stream.Collectors.toSet());
            assertThat(covers.coveredOwners(standIn, day)).as(day.toString()).isEqualTo(reversed);
        }
        assertThat(covers.coveredOwners(standIn, today().plusDays(1))).containsExactlyInAnyOrder(first, second);
        assertThat(covers.coveredOwners(standIn, today().plusDays(3))).isEmpty();
    }

    @Test
    @DisplayName("A cancelled cover, or a stand-in who is locked or no longer SALES_STAFF, covers nobody - as in "
            + "activeCovers")
    void aCoverThatCoversNothingIsLeftOut() {
        UUID cancelledStandIn = people.salesperson();
        UUID lockedStandIn = people.salesperson();
        UUID demotedStandIn = people.salesperson();
        UUID a = people.salesperson();
        UUID b = people.salesperson();
        UUID c = people.salesperson();
        people.cover(a, cancelledStandIn, today());
        people.cover(b, lockedStandIn, today());
        people.cover(c, demotedStandIn, today());
        UUID cancelled = jdbc.queryForObject("SELECT id FROM identity.staff_cover WHERE user_id = ?", UUID.class, a);
        coverService.cancel(cancelled, a, false);
        people.lock(lockedStandIn);
        tx.executeWithoutResult(status -> jdbc.update("""
                DELETE FROM identity.user_role WHERE user_id = ?
                   AND role_id = (SELECT id FROM identity.app_role WHERE code = 'SALES_STAFF')""", demotedStandIn));

        assertThat(covers.activeCovers(List.of(a, b, c), today())).isEmpty();
        assertThat(covers.coveredOwners(cancelledStandIn, today())).isEmpty();
        assertThat(covers.coveredOwners(lockedStandIn, today())).isEmpty();
        assertThat(covers.coveredOwners(demotedStandIn, today())).isEmpty();
    }

    @Test
    @DisplayName("Null in, nothing out")
    void nullIsEmpty() {
        assertThat(covers.coveredOwners(null, today())).isEmpty();
        assertThat(covers.coveredOwners(people.salesperson(), null)).isEmpty();
    }

    private LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }
}
