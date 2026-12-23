package com.stockflow.order;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.contracts.PlateSetExpiring;
import com.stockflow.order.internal.domain.PlateRetiredKind;
import com.stockflow.order.internal.service.PlateSetExpiryNotices;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.WarehousePrints;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Khuôn sắp hết hạn lưu" (B3.4; LUONG-NGHIEP-VU 4.4): a kept set in use is announced from N days before its
 * keep-until day (N = {@code plate_setting.expiry_notice_days}), on the Vietnam day, once per storage period, again
 * after an extension starts a new one; never a set made for every run, one not made, a retired one, or one whose day
 * has passed. Played on future days the test chooses, each case on a set of its own; the job itself is off in tests.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class PlateSetExpiryNoticeIntegrationTest {

    @MockitoBean JwtDecoder decoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEvents events;
    @Autowired PlateSetExpiryNotices notices;
    @Autowired PlateSetService plateSets;

    private UUID coordinator;
    private UUID customer;
    private LocalDate today;
    private int noticeDays;
    private int idleMonths;

    @BeforeEach
    void setUp() {
        coordinator = new StaffFixtures(jdbc, tx, entityManager).staff("PRODUCTION_COORDINATOR");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        today = LocalDate.now(BusinessCalendar.ZONE);
        noticeDays = jdbc.queryForObject("SELECT expiry_notice_days FROM ordering.plate_setting WHERE id = 1",
                Integer.class);
        idleMonths = jdbc.queryForObject("SELECT plate_idle_months FROM product.print_methods WHERE code = 'FLEXO'",
                Integer.class);
    }

    @Test
    @DisplayName("SOAT-LUONG-B B-3: one set refused at its claim (retired meanwhile) costs only its own notice - the "
            + "others are told in the same run, and a rerun tells nobody twice")
    void oneSetRefusedCostsOnlyItsOwnNotice() {
        LocalDate about = today.plusDays(noticeDays + 60);
        Kept refused = keptSet(about);
        Kept told = keptSet(about.plusDays(1));
        LocalDate day = told.keepUntil().minusDays(noticeDays);
        // A set retired between the run's read and its claim: plate_set_expiry_notice refuses the claim. A trigger of
        // the test's own plays the retirement, for this set only, and goes again at the end.
        // Committed DDL (the pool does not auto-commit), so the job's own transactions meet it.
        tx.executeWithoutResult(s -> {
            jdbc.execute("CREATE TABLE public.test_refused_plate_set (id UUID PRIMARY KEY)");
            jdbc.update("INSERT INTO public.test_refused_plate_set (id) VALUES (?)", refused.set());
            jdbc.execute("""
                    CREATE OR REPLACE FUNCTION public.test_refuse_expiry_notice() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF EXISTS (SELECT 1 FROM public.test_refused_plate_set r WHERE r.id = NEW.plate_set_id) THEN
                            RAISE EXCEPTION 'plate set retired meanwhile (test)';
                        END IF;
                        RETURN NEW;
                    END $$""");
            jdbc.execute("CREATE TRIGGER test_refuse_expiry_notice BEFORE INSERT ON ordering.plate_set_expiry_notice "
                    + "FOR EACH ROW EXECUTE FUNCTION public.test_refuse_expiry_notice()");
        });
        try {
            assertThat(announce(day, 10)).extracting(PlateSetExpiring::plateSetId).as("the other set is still told")
                    .contains(told.set()).doesNotContain(refused.set());
            assertThat(notices(told.set())).containsExactly(told.keepUntil());
            assertThat(notices(refused.set())).isEmpty();
        } finally {
            tx.executeWithoutResult(s -> {
                jdbc.execute("DROP TRIGGER IF EXISTS test_refuse_expiry_notice ON ordering.plate_set_expiry_notice");
                jdbc.execute("DROP FUNCTION IF EXISTS public.test_refuse_expiry_notice()");
                jdbc.execute("DROP TABLE IF EXISTS public.test_refused_plate_set");
            });
        }
        assertThat(announce(day, 11)).extracting(PlateSetExpiring::plateSetId).as("a rerun: only the one not told")
                .contains(refused.set()).doesNotContain(told.set());
    }

    @Test
    @DisplayName("Told from N days before the last day, not N+1; once per period: later days and later ticks tell "
            + "nothing more")
    void exactlyNDaysBeforeOncePerPeriod() {
        Kept kept = keptSet(today.plusDays(noticeDays + 40));

        assertThat(announce(kept.keepUntil().minusDays(noticeDays + 1L), 10)).as("N+1 days before").isEmpty();
        assertThat(announce(kept.keepUntil().minusDays(noticeDays), 10)).as("N days before").singleElement()
                .satisfies(e -> {
                    assertThat(e.keepUntil()).isEqualTo(kept.keepUntil());
                    assertThat(e.day()).isEqualTo(kept.keepUntil().minusDays(noticeDays));
                    assertThat(e.customerId()).isEqualTo(customer);
                    assertThat(e.skus()).containsExactly(kept.sku());
                });
        assertThat(announce(kept.keepUntil().minusDays(noticeDays), 15)).as("a later tick that day").isEmpty();
        assertThat(announce(kept.keepUntil().minusDays(noticeDays - 1L), 10)).as("N-1, already told").isEmpty();
        assertThat(announce(kept.keepUntil(), 10)).as("its last day, already told").isEmpty();
        assertThat(notices(kept.set())).containsExactly(kept.keepUntil());
    }

    @Test
    @DisplayName("A period not told on its N-th day (the application was down) is told on the next run, N-1 days "
            + "before; on its last day still; not once it has passed")
    void caughtUpBeforeTheEndNeverAfter() {
        Kept late = keptSet(today.plusDays(noticeDays + 41));
        assertThat(announce(late.keepUntil().minusDays(noticeDays - 1L), 10)).as("N-1 days before, not told yet")
                .singleElement().satisfies(e -> assertThat(e.keepUntil()).isEqualTo(late.keepUntil()));

        Kept lastDay = keptSet(today.plusDays(noticeDays + 42));
        assertThat(announce(lastDay.keepUntil(), 23)).as("on its last day").hasSize(1);

        Kept passed = keptSet(today.plusDays(noticeDays + 43));
        assertThat(announce(passed.keepUntil().plusDays(1), 10)).as("expired: the day has passed").isEmpty();
        assertThat(notices(passed.set())).isEmpty();
    }

    @Test
    @DisplayName("The Vietnam day decides: 00:30 in Vietnam on the N-th day (still the day before in UTC) tells, "
            + "23:30 the evening before does not")
    void vietnamDay() {
        Kept kept = keptSet(today.plusDays(noticeDays + 44));
        LocalDate nth = kept.keepUntil().minusDays(noticeDays);
        assertThat(announce(nth.minusDays(1), LocalTime.of(23, 30))).as("23:30 the day before").isEmpty();
        Instant halfPastMidnight = nth.atTime(0, 30).atZone(BusinessCalendar.ZONE).toInstant();
        assertThat(halfPastMidnight.atZone(java.time.ZoneOffset.UTC).toLocalDate()).isEqualTo(nth.minusDays(1));
        assertThat(announce(halfPastMidnight)).as("00:30 on the N-th day").singleElement()
                .satisfies(e -> assertThat(e.day()).isEqualTo(nth));
    }

    @Test
    @DisplayName("\"Vẫn dùng được\" to a later day starts a new period: nothing until its N-th day, then told again")
    void extensionStartsANewPeriod() {
        Kept kept = keptSet(today.plusDays(noticeDays + 45));
        assertThat(announce(kept.keepUntil().minusDays(noticeDays), 10)).hasSize(1);

        LocalDate extended = kept.keepUntil().plusDays(100);
        plateSets.extend(kept.set(), version(kept.set()), extended, null, "còn tốt", coordinator);

        assertThat(announce(kept.keepUntil().minusDays(noticeDays - 5L), 10)).as("the old period's days").isEmpty();
        assertThat(announce(extended.minusDays(noticeDays + 1L), 10)).as("N+1 days before the new end").isEmpty();
        assertThat(announce(extended.minusDays(noticeDays), 10)).as("N days before the new end").singleElement()
                .satisfies(e -> assertThat(e.keepUntil()).isEqualTo(extended));
        assertThat(announce(extended.minusDays(noticeDays), 11)).isEmpty();
        assertThat(notices(kept.set())).containsExactly(kept.keepUntil(), extended);
    }

    @Test
    @DisplayName("Nothing for plates made for every run, plates not made yet, or a retired set")
    void neverPerRunNotMadeOrRetired() {
        // Never produced: a SKU produced before has its plates made and kept since B2.5 (CustomerSkuRows.produced).
        CustomerSkuRows.Issued perRunSku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false);
        UUID perRun = jdbc.queryForObject("""
                SELECT s.id FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
                 WHERE p.sku = ? AND s.status <> 'RETIRED'""", UUID.class, perRunSku.sku());
        assertThat(jdbc.queryForObject("SELECT plate_reuse FROM ordering.plate_set WHERE id = ?", String.class,
                perRun)).isEqualTo("PER_RUN");
        String notMadeSku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        UUID notMade = tx.execute(s -> PlateSetRows.notMade(jdbc, notMadeSku));
        Kept retired = keptSet(today.plusDays(noticeDays + 46));
        plateSets.retire(retired.set(), version(retired.set()), PlateRetiredKind.WORN, "mòn", coordinator);

        for (int before = noticeDays; before >= 0; before -= 10) {
            List<UUID> told = announce(retired.keepUntil().minusDays(before), 10).stream()
                    .map(PlateSetExpiring::plateSetId).toList();
            assertThat(told).doesNotContain(perRun, notMade, retired.set());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.plate_set_expiry_notice WHERE plate_set_id IN "
                + "(?, ?, ?)", Long.class, perRun, notMade, retired.set())).isZero();
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    private record Kept(UUID set, String sku, LocalDate keepUntil) {
    }

    /**
     * A kept FLEXO set of a new SKU of the customer, made at a demo warehouse so that, with no production after its
     * making, its keep-until day is {@code about} (as the domain counts months from the making day).
     */
    private Kept keptSet(LocalDate about) {
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        UUID set = tx.execute(s -> PlateSetRows.notMade(jdbc, sku));
        LocalDate madeOn = about.minusMonths(idleMonths);
        UUID warehouse = jdbc.queryForObject("SELECT id FROM warehouse.warehouse WHERE prefix = 'DNI'", UUID.class);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by,
                                                           changed_at)
                    VALUES (gen_random_uuid(), ?, 'MADE', ?, ?, NOW())""", set, WarehousePrints.workshopOf(jdbc, warehouse), coordinator);
            jdbc.update("UPDATE ordering.plate_set SET status = 'IN_USE', holder_workshop_id = ?, made_on = ? "
                    + "WHERE id = ?", WarehousePrints.workshopOf(jdbc, warehouse), madeOn, set);
        });
        LocalDate keepUntil = plateSets.get(set).keepUntil();
        assertThat(keepUntil).as("the domain's day").isEqualTo(madeOn.plusMonths(idleMonths));
        return new Kept(set, sku, keepUntil);
    }

    /** The events of this test's sets published by a run at {@code time} (Vietnam) of {@code day}. */
    private List<PlateSetExpiring> announce(LocalDate day, int hour) {
        return announce(day, LocalTime.of(hour, 0));
    }

    private List<PlateSetExpiring> announce(LocalDate day, LocalTime time) {
        return announce(day.atTime(time).atZone(BusinessCalendar.ZONE).toInstant());
    }

    private List<PlateSetExpiring> announce(Instant at) {
        long before = events.stream(PlateSetExpiring.class).count();
        notices.announce(at);
        List<UUID> mine = jdbc.queryForList("""
                SELECT p.plate_set_id FROM ordering.plate_set_sku p JOIN product.customer_skus c
                    ON c.id = p.customer_sku_id WHERE c.customer_id = ?""", UUID.class, customer);
        return events.stream(PlateSetExpiring.class).skip(before).filter(e -> mine.contains(e.plateSetId()))
                .toList();
    }

    private List<LocalDate> notices(UUID set) {
        return jdbc.queryForList("SELECT keep_until FROM ordering.plate_set_expiry_notice WHERE plate_set_id = ? "
                + "ORDER BY keep_until", LocalDate.class, set);
    }

    private long version(UUID set) {
        return jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, set);
    }
}
