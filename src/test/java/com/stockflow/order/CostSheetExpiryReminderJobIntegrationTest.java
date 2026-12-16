package com.stockflow.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.security.Role;
import com.stockflow.contracts.CostSheetsExpiring;
import com.stockflow.order.internal.service.CostSheetNotices;
import com.stockflow.support.CostSheetRows;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SecuredMvc;
import com.stockflow.support.StaffFixtures;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The Accountant's reminder of the cost sheets about to expire (ADR-0021; KE-HOACH 3.2c T1; B2.8): once a working day
 * from the opening hour, the SKUs in use first, nothing on a Sunday or before opening, nothing twice in a day; and the
 * same list over {@code GET /cost-sheets/expiring}. Played on days the test chooses, after today, so no other test's
 * run of the day stands in the way; the scheduled job itself is off in tests.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.upload-inspection.enabled=false",
        "stockflow.catalog.projection-retry-ms=3600000"})
class CostSheetExpiryReminderJobIntegrationTest {

    @Autowired MockMvc mvc;
    @MockitoBean JwtDecoder decoder;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired ApplicationEvents events;
    @Autowired CostSheetNotices notices;

    private UUID accountant;
    private UUID customer;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        accountant = new StaffFixtures(jdbc, tx, entityManager).staff("ACCOUNTANT");
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        today = LocalDate.now(BusinessCalendar.ZONE);
    }

    @Test
    @DisplayName("A working day from 08:00: one notice of the sheets ending within the notice days, the SKUs in use "
            + "first; a second run that day, a Sunday, or before opening tells nothing")
    void inUseFirstOnceAWorkingDay() {
        LocalDate day = workingDayFrom(today.plusDays(3));
        int notice = jdbc.queryForObject("SELECT cost_expiry_notice_days FROM ordering.pricing_policy", Integer.class);
        String idle = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false).sku();
        String used = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 10).sku();
        String later = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false).sku();
        UUID idleSheet = CostSheetRows.sheet(jdbc, tx, idle, accountant, today, day.plusDays(1),
                new long[][] {{1, 500}});
        UUID usedSheet = CostSheetRows.sheet(jdbc, tx, used, accountant, today, day.plusDays(notice),
                new long[][] {{1, 600}});
        UUID laterSheet = CostSheetRows.sheet(jdbc, tx, later, accountant, today, day.plusDays(notice + 1),
                new long[][] {{1, 700}});
        Set<UUID> mine = Set.of(idleSheet, usedSheet, laterSheet);

        assertThat(notices.remindExpiring(at(day, LocalTime.of(7, 59))).ran()).as("before opening").isFalse();
        LocalDate sunday = today.plusDays(1);
        while (sunday.getDayOfWeek() != DayOfWeek.SUNDAY) {
            sunday = sunday.plusDays(1);
        }
        assertThat(notices.remindExpiring(at(sunday, LocalTime.of(10, 0))).ran()).as("not a working day").isFalse();
        assertThat(events.stream(CostSheetsExpiring.class)).isEmpty();

        CostSheetNotices.Outcome first = notices.remindExpiring(at(day, LocalTime.of(8, 5)));
        assertThat(first.ran()).isTrue();
        assertThat(first.day()).isEqualTo(day);
        assertThat(events.stream(CostSheetsExpiring.class)).singleElement().satisfies(e -> {
            assertThat(e.day()).isEqualTo(day);
            List<UUID> ordered = new ArrayList<>();
            e.sheets().stream().filter(s -> mine.contains(s.sheetId())).forEach(s -> ordered.add(s.sheetId()));
            assertThat(ordered).as("in use first, though it ends later; one past the notice days left out")
                    .containsExactly(usedSheet, idleSheet);
            assertThat(e.sheets()).filteredOn(s -> s.sheetId().equals(usedSheet)).singleElement()
                    .satisfies(s -> assertThat(s.inUse()).isTrue());
            assertThat(e.sheets()).filteredOn(s -> s.sheetId().equals(idleSheet)).singleElement()
                    .satisfies(s -> assertThat(s.inUse()).isFalse());
            // In use first across the whole list, not only this test's sheets.
            boolean seenIdle = false;
            for (CostSheetsExpiring.Sheet s : e.sheets()) {
                assertThat(seenIdle && s.inUse()).as("no SKU in use after one that is not").isFalse();
                seenIdle |= !s.inUse();
            }
        });
        assertThat(jdbc.queryForObject("SELECT sheet_count FROM ordering.cost_sheet_notice_run "
                + "WHERE kind = 'EXPIRY_REMINDER' AND day = ?", Integer.class, day)).isEqualTo(first.sheets());

        assertThat(notices.remindExpiring(at(day, LocalTime.of(8, 10))).ran()).as("once a day").isFalse();
        assertThat(notices.remindExpiring(at(day, LocalTime.of(16, 0))).ran()).isFalse();
        assertThat(events.stream(CostSheetsExpiring.class)).hasSize(1);
    }

    @Test
    @DisplayName("GET /cost-sheets/expiring: the same list for the Accountant and the Sales Manager, with the customer, "
            + "the days left and whether a band goes with an extension")
    void expiringOverHttp() throws Exception {
        UUID manager = new StaffFixtures(jdbc, tx, entityManager).staff("SALES_MANAGER");
        String idle = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false).sku();
        String used = CustomerSkuRows.issueApproved(jdbc, tx, entityManager, customer, 10).sku();
        UUID idleSheet = CostSheetRows.sheet(jdbc, tx, idle, accountant, today, today.plusDays(1),
                new long[][] {{1, 500}});
        UUID usedSheet = CostSheetRows.sheet(jdbc, tx, used, accountant, today, today.plusDays(2),
                new long[][] {{1, 600}});
        SecuredMvc http = new SecuredMvc(mvc, decoder);
        for (Role role : List.of(Role.ACCOUNTANT, Role.SALES_MANAGER)) {
            JsonNode list = mapper.readTree(http.asRole(role, role == Role.ACCOUNTANT ? accountant : manager,
                            get("/api/v1/cost-sheets/expiring").param("withinDays", "2"))
                    .andExpect(status().isOk()).andReturn().getResponse()
                    .getContentAsString(StandardCharsets.UTF_8)).path("data");
            List<String> ids = new ArrayList<>();
            list.forEach(n -> {
                if (n.at("/sheetId").asText().equals(idleSheet.toString())
                        || n.at("/sheetId").asText().equals(usedSheet.toString())) {
                    ids.add(n.at("/sheetId").asText());
                }
            });
            assertThat(ids).containsExactly(usedSheet.toString(), idleSheet.toString());
            list.forEach(n -> {
                if (n.at("/sheetId").asText().equals(idleSheet.toString())) {
                    assertThat(n.at("/daysLeft").asLong()).isEqualTo(1);
                    assertThat(n.at("/inUse").asBoolean()).isFalse();
                    assertThat(n.at("/ownBand").asBoolean()).isFalse();
                    assertThat(n.at("/customerName").asText()).isNotBlank();
                    assertThat(n.at("/version").asLong()).isZero();
                }
            });
        }
        JsonNode narrow = mapper.readTree(http.asRole(Role.ACCOUNTANT, accountant,
                        get("/api/v1/cost-sheets/expiring").param("withinDays", "1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
        List<String> narrowIds = new ArrayList<>();
        narrow.forEach(n -> narrowIds.add(n.at("/sheetId").asText()));
        assertThat(narrowIds).contains(idleSheet.toString()).doesNotContain(usedSheet.toString());
    }

    @Test
    @DisplayName("A sheet of a BLOCKED or OBSOLETE SKU, which cannot be extended, is neither in the reminder nor in "
            + "GET /cost-sheets/expiring (SOAT-CODE-5 F3); the ACTIVE SKU's sheet ending the same day is")
    void retiredSkusAreLeftOut() throws Exception {
        LocalDate day = workingDayFrom(today.plusDays(40));
        String active = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false).sku();
        String blocked = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false).sku();
        String obsolete = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10, "EXEMPT", false).sku();
        UUID activeSheet = CostSheetRows.sheet(jdbc, tx, active, accountant, today, day.plusDays(1),
                new long[][] {{1, 500}});
        UUID blockedSheet = CostSheetRows.sheet(jdbc, tx, blocked, accountant, today, day.plusDays(1),
                new long[][] {{1, 500}});
        UUID obsoleteSheet = CostSheetRows.sheet(jdbc, tx, obsolete, accountant, today, day.plusDays(1),
                new long[][] {{1, 500}});
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE product.customer_skus SET status = 'BLOCKED' WHERE sku = ?", blocked);
            jdbc.update("UPDATE product.customer_skus SET status = 'OBSOLETE', obsoleted_at = NOW() WHERE sku = ?",
                    obsolete);
        });

        assertThat(notices.remindExpiring(at(day, LocalTime.of(9, 0))).ran()).isTrue();
        assertThat(events.stream(CostSheetsExpiring.class)).singleElement().satisfies(e -> assertThat(e.sheets())
                .extracting(CostSheetsExpiring.Sheet::sheetId).contains(activeSheet)
                .doesNotContain(blockedSheet, obsoleteSheet));

        JsonNode list = mapper.readTree(new SecuredMvc(mvc, decoder).asRole(Role.ACCOUNTANT, accountant,
                        get("/api/v1/cost-sheets/expiring").param("withinDays", "60"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
        List<String> ids = new ArrayList<>();
        list.forEach(n -> ids.add(n.at("/sheetId").asText()));
        assertThat(ids).contains(activeSheet.toString())
                .doesNotContain(blockedSheet.toString(), obsoleteSheet.toString());
    }

    private static LocalDate workingDayFrom(LocalDate day) {
        LocalDate d = day;
        while (!BusinessHours.standard().isWorkingDay(d)) {
            d = d.plusDays(1);
        }
        return d;
    }

    private static Instant at(LocalDate day, LocalTime time) {
        return ZonedDateTime.of(day, time, BusinessCalendar.ZONE).toInstant();
    }
}
