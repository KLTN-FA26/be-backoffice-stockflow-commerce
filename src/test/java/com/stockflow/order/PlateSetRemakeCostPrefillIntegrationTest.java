package com.stockflow.order;

import com.stockflow.order.internal.domain.PlateRetiredKind;
import com.stockflow.order.internal.domain.PlateSetCause;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlatePriceRows;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.StaffFixtures;
import com.stockflow.support.WarehousePrints;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What making a plate set again costs (KE-HOACH 3.2c T5; B2.8; SOAT-CODE-5 F4; owner decision 23/12/2026): a kept set
 * worn out shows its plates at the price listed today; once it has been made again it shows none, so the screen does not
 * invite a second remake of the same set. The set is made the way a production order going into production makes it, written as rows.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
class PlateSetRemakeCostPrefillIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;
    @Autowired PlateSetService plateSets;

    @Test
    @DisplayName("Worn: what making it again costs is shown; made again: the old set shows none, nor the new one not made yet")
    void noPrefillOnceMadeAgain() {
        UUID coordinator = new StaffFixtures(jdbc, tx, entityManager).staff("PRODUCTION_COORDINATOR");
        UUID customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        String sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 10).sku();
        UUID set = tx.execute(s -> PlateSetRows.notMade(jdbc, sku));
        UUID warehouse = jdbc.queryForObject("SELECT id FROM warehouse.warehouse WHERE prefix = 'DNI'", UUID.class);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by,
                                                           changed_at)
                    VALUES (gen_random_uuid(), ?, 'MADE', ?, ?, NOW())""", set, WarehousePrints.workshopOf(jdbc, warehouse), coordinator);
            jdbc.update("UPDATE ordering.plate_set SET status = 'IN_USE', holder_workshop_id = ?, made_on = ? "
                    + "WHERE id = ?", WarehousePrints.workshopOf(jdbc, warehouse), LocalDate.now().minusMonths(1), set);
        });
        assertThat(plateSets.get(set).remakePrice()).as("in use, not expired").isNull();

        plateSets.retire(set, version(set), PlateRetiredKind.WORN, "mòn", coordinator);
        BigDecimal listed = PlatePriceRows.general(jdbc, "FLEXO");
        assertThat(plateSets.get(set).remakePrice()).as("worn: its plates again, at the price listed today")
                .satisfies(price -> {
                    assertThat(price.plateCount()).isEqualTo(4);
                    assertThat(price.unitPrice()).isEqualByComparingTo(listed);
                    assertThat(price.amount()).isEqualByComparingTo(listed.multiply(BigDecimal.valueOf(4)));
                });

        UUID remade = plateSets.remake(set, version(set), PlateSetCause.REMAKE_WORN, false, null, null,
                null, coordinator).id();
        assertThat(plateSets.get(set).remakePrice()).as("made again already").isNull();
        assertThat(plateSets.get(remade).remakePrice()).as("the new set, not made yet").isNull();
    }

    private long version(UUID set) {
        return jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, set);
    }
}
