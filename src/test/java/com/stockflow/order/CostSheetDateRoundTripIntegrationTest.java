package com.stockflow.order;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.order.internal.domain.CostBreak;
import com.stockflow.order.internal.service.CostSheetService;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SOAT-CODE-1 U1: a cost sheet's {@code DATE} columns keep the {@code LocalDate} given, whatever the JVM's own zone,
 * under {@code hibernate.jdbc.time_zone: UTC}. That setting shifted a {@code LocalTime} by the JVM's offset (08:00 read
 * back as 16:00, {@code PricingPolicyJpaEntity}); a date bound through a UTC calendar from a JVM at UTC+7 would be
 * written a day early, and a sheet would start or end on the wrong day. Written through Hibernate, read back both by
 * Hibernate and as the column's own text.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
class CostSheetDateRoundTripIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired CostSheetService costSheets;

    @Test
    @DisplayName("valid_from / valid_until round-trip the same LocalDate with the JVM at UTC+7, UTC and UTC-10")
    void datesDoNotShift() {
        UUID accountant = new StaffFixtures(jdbc, tx, entityManager).staff("ACCOUNTANT");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        TimeZone jvm = TimeZone.getDefault();
        try {
            for (String zone : List.of("Asia/Ho_Chi_Minh", "UTC", "Pacific/Honolulu")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                LocalDate today = LocalDate.now(BusinessCalendar.ZONE);
                LocalDate from = today.minusDays(3);
                LocalDate until = today.plusDays(5);

                CostSheetService.SheetView saved = costSheets.enter(new CostSheetService.EnterCostSheetCommand(sku,
                        from, until, List.of(new CostBreak(1, BigDecimal.valueOf(900))), null, null), accountant);

                Map<String, Object> column = jdbc.queryForMap("SELECT valid_from::text AS valid_from, "
                        + "valid_until::text AS valid_until FROM ordering.sku_cost_sheet WHERE id = ?", saved.id());
                assertThat(column).as("as stored, JVM in %s", zone)
                        .containsEntry("valid_from", from.toString()).containsEntry("valid_until", until.toString());
                CostSheetService.SheetView read = costSheets.get(saved.id());
                assertThat(read.validFrom()).as("read back, JVM in %s", zone).isEqualTo(from);
                assertThat(read.validUntil()).as("read back, JVM in %s", zone).isEqualTo(until);
            }
        } finally {
            TimeZone.setDefault(jvm);
        }
    }
}
