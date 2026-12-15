package com.stockflow.order;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.BusinessHours;
import com.stockflow.contracts.CostSheetDigestDue;
import com.stockflow.order.internal.domain.CostBreak;
import com.stockflow.order.internal.service.CostSheetNotices;
import com.stockflow.order.internal.service.CostSheetService;
import com.stockflow.order.internal.service.MarginPolicyService;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.StaffFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Sales Manager's daily digest of the cost sheets saved (ADR-0021; KE-HOACH 3.2c T4; B2.8): working days only,
 * from the policy's digest time, the sheets saved since the last digest, each flagged when the sheet it replaced had a
 * SKU band of its own ("Giữ như bảng trước?") - never an extension, which carries the band; nothing published on a day
 * with nothing saved; once a day. The last digest is set just before the sheets are saved (a run of today, as the job
 * would have written it), and the digest is played on the next working days.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@RecordApplicationEvents
class CostSheetDigestJobIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEvents events;
    @Autowired CostSheetNotices notices;
    @Autowired CostSheetService costSheets;
    @Autowired MarginPolicyService marginPolicies;

    @Test
    @DisplayName("Since the last digest, working days only, from the digest time, once a day; the previous band flagged "
            + "except on an extension; a day with nothing saved publishes nothing")
    void digest() {
        StaffFixtures staff = new StaffFixtures(jdbc, tx, entityManager);
        UUID accountant = staff.staff("ACCOUNTANT");
        UUID manager = staff.staff("SALES_MANAGER");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        LocalDate today = LocalDate.now(BusinessCalendar.ZONE);
        // Today's digest, as the job would have written it a moment ago: the next one starts here.
        Instant last = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusMillis(1);
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
                VALUES ('DIGEST', ?, ?, ?, 0, ?)""", BusinessCalendar.date(last),
                Timestamp.from(last.minus(1, ChronoUnit.DAYS)), Timestamp.from(last), Timestamp.from(last)));

        String banded = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        String extended = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        String plain = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        UUID bandedFirst = withBand(banded, accountant, manager, today);
        UUID extendedFirst = withBand(extended, accountant, manager, today);
        UUID bandedSecond = costSheets.enter(new CostSheetService.EnterCostSheetCommand(banded, null, null,
                List.of(new CostBreak(1, BigDecimal.valueOf(1100))), null, null), accountant).id();
        UUID extendedSecond = costSheets.extend(extendedFirst, jdbc.queryForObject(
                "SELECT version FROM ordering.sku_cost_sheet WHERE id = ?", Long.class, extendedFirst), accountant).id();
        UUID plainSheet = costSheets.enter(new CostSheetService.EnterCostSheetCommand(plain, null, null,
                List.of(new CostBreak(1, BigDecimal.valueOf(900))), null, null), accountant).id();

        LocalDate day = BusinessHours.standard().isWorkingDay(today.plusDays(1)) ? today.plusDays(1)
                : today.plusDays(2);
        LocalDate sunday = today.plusDays(1);
        while (sunday.getDayOfWeek() != DayOfWeek.SUNDAY) {
            sunday = sunday.plusDays(1);
        }
        assertThat(notices.sendDigest(at(sunday, LocalTime.of(10, 0))).ran()).as("not a working day").isFalse();
        assertThat(notices.sendDigest(at(day, LocalTime.of(7, 0))).ran()).as("before the digest time").isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.cost_sheet_notice_run WHERE kind = 'DIGEST' "
                + "AND day IN (?, ?)", Long.class, sunday, day)).isZero();

        Instant run = at(day, LocalTime.of(9, 0));
        CostSheetNotices.Outcome outcome = notices.sendDigest(run);
        assertThat(outcome.ran()).isTrue();
        assertThat(events.stream(CostSheetDigestDue.class)).singleElement().satisfies(e -> {
            assertThat(e.day()).isEqualTo(day);
            Map<UUID, CostSheetDigestDue.Sheet> byId = new LinkedHashMap<>();
            e.sheets().forEach(s -> byId.put(s.sheetId(), s));
            assertThat(byId).containsKeys(bandedFirst, extendedFirst, bandedSecond, extendedSecond, plainSheet);
            assertThat(byId.get(bandedSecond).previousOverride()).as("the sheet it replaced had a band").isTrue();
            assertThat(byId.get(bandedSecond).origin()).isEqualTo("ENTERED");
            assertThat(byId.get(extendedSecond).previousOverride()).as("an extension carries the band").isFalse();
            assertThat(byId.get(extendedSecond).origin()).isEqualTo("EXTENDED");
            assertThat(byId.get(plainSheet).previousOverride()).isFalse();
            assertThat(byId.get(bandedFirst).previousOverride()).isFalse();
        });
        assertThat(jdbc.queryForMap("SELECT covered_from, covered_until FROM ordering.cost_sheet_notice_run "
                + "WHERE kind = 'DIGEST' AND day = ?", day)).satisfies(row -> {
                    assertThat(((Timestamp) row.get("covered_from")).toInstant()).isEqualTo(last);
                    assertThat(((Timestamp) row.get("covered_until")).toInstant()).isEqualTo(run);
                });

        assertThat(notices.sendDigest(run).ran()).as("once a day").isFalse();
        assertThat(notices.sendDigest(at(day, LocalTime.of(15, 0))).ran()).isFalse();
        assertThat(events.stream(CostSheetDigestDue.class)).hasSize(1);

        LocalDate next = day.plusDays(1);
        while (!BusinessHours.standard().isWorkingDay(next)) {
            next = next.plusDays(1);
        }
        CostSheetNotices.Outcome empty = notices.sendDigest(at(next, LocalTime.of(9, 0)));
        assertThat(empty.ran()).as("it ran and kept its day").isTrue();
        assertThat(empty.sheets()).isZero();
        assertThat(events.stream(CostSheetDigestDue.class)).as("nothing saved: nothing told").hasSize(1);
    }

    /**
     * SOAT-CODE-5 F2: a sheet whose transaction is still open when the digest reads - its entered_at already before the
     * digest's moment - is not in that digest, and is in the next one once committed; a sheet the first digest listed is
     * not listed again. Played on days of its own, weeks ahead, after a run of the day before them (as the job would
     * have left it), so no other test's run of the day stands in the way.
     */
    @Test
    @DisplayName("A sheet committed after a digest read is in the next digest; none is listed twice")
    void aSheetCommittedAfterTheDigestReadIsInTheNextOne() throws Exception {
        UUID accountant = new StaffFixtures(jdbc, tx, entityManager).staff("ACCOUNTANT");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        LocalDate today = LocalDate.now(BusinessCalendar.ZONE);
        LocalDate first = workingDayFrom(today.plusDays(70));
        LocalDate second = workingDayFrom(first.plusDays(1));
        LocalDate before = previousWorkingDay(first);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
                VALUES ('DIGEST', ?, ?, ?, 0, ?)""", before, Timestamp.from(now.minus(1, ChronoUnit.DAYS)),
                Timestamp.from(at(before, LocalTime.of(9, 0))), Timestamp.from(now)));

        String committedSku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        String lateSku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        UUID committed = costSheets.enter(new CostSheetService.EnterCostSheetCommand(committedSku, null, null,
                List.of(new CostBreak(1, BigDecimal.valueOf(800))), null, null), accountant).id();

        CountDownLatch saved = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<UUID> late = pool.submit(() -> tx.execute(s -> {
                UUID id = costSheets.enter(new CostSheetService.EnterCostSheetCommand(lateSku, null, null,
                        List.of(new CostBreak(1, BigDecimal.valueOf(850))), null, null), accountant).id();
                saved.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return id;
            }));
            assertThat(saved.await(30, TimeUnit.SECONDS)).as("the late sheet is saved, not committed").isTrue();

            assertThat(notices.sendDigest(at(first, LocalTime.of(9, 0))).ran()).isTrue();
            release.countDown();
            UUID lateId = late.get(30, TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT entered_at FROM ordering.sku_cost_sheet WHERE id = ?",
                    Timestamp.class, lateId).toInstant()).as("entered before the first digest read")
                    .isBefore(at(first, LocalTime.of(9, 0)));

            assertThat(notices.sendDigest(at(second, LocalTime.of(9, 0))).ran()).isTrue();
            List<CostSheetDigestDue> digests = events.stream(CostSheetDigestDue.class).toList();
            assertThat(digests).extracting(CostSheetDigestDue::day).containsExactly(first, second);
            assertThat(digests.get(0).sheets()).extracting(CostSheetDigestDue.Sheet::sheetId).contains(committed)
                    .doesNotContain(lateId);
            assertThat(digests.get(1).sheets()).extracting(CostSheetDigestDue.Sheet::sheetId).contains(lateId)
                    .doesNotContain(committed);
            assertThat(jdbc.queryForObject("SELECT day FROM ordering.cost_sheet_digest_item WHERE cost_sheet_id = ?",
                    LocalDate.class, lateId)).isEqualTo(second);
            assertThat(jdbc.queryForObject("SELECT sheet_count FROM ordering.cost_sheet_notice_run WHERE kind = "
                    + "'DIGEST' AND day = ?", Integer.class, second)).isEqualTo(digests.get(1).sheets().size());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static LocalDate workingDayFrom(LocalDate day) {
        LocalDate d = day;
        while (!BusinessHours.standard().isWorkingDay(d)) {
            d = d.plusDays(1);
        }
        return d;
    }

    /** The working day before {@code day}. */
    private static LocalDate previousWorkingDay(LocalDate day) {
        LocalDate d = day.minusDays(1);
        while (!BusinessHours.standard().isWorkingDay(d)) {
            d = d.minusDays(1);
        }
        return d;
    }

    private UUID withBand(String sku, UUID accountant, UUID manager, LocalDate today) {
        UUID sheet = CostSheetRows.sheet(jdbc, tx, sku, accountant, today, today.plusDays(20),
                new long[][] {{1, 1000}});
        marginPolicies.putOverride(sheet, new MarginPolicyService.PutOverrideCommand(null, new BigDecimal("10"),
                new BigDecimal("30"), Map.of(), "khách lớn", null), manager);
        return sheet;
    }

    private static Instant at(LocalDate day, LocalTime time) {
        return ZonedDateTime.of(day, time, BusinessCalendar.ZONE).toInstant();
    }
}
