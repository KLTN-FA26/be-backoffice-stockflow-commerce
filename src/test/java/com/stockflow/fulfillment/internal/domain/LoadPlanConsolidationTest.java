package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** The consolidation switch on a plan and the delivery key (VC-13; HOP-DONG-API §1.11, O-15). */
class LoadPlanConsolidationTest {

    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();

    private static LoadPlan plan(boolean consolidation) {
        return LoadPlan.draft(UUID.randomUUID(), "LP-1", UUID.randomUUID(), UUID.randomUUID(),
                SelectionMode.SINGLE_TYPE, null, LoadPlan.SOURCE_ORDER, consolidation);
    }

    @Test
    @DisplayName("O-15: the key is customer, ward, province and the street lines trimmed, collapsed, lower-cased")
    void deliveryKey() {
        DeliveryKey a = DeliveryKey.of(CUSTOMER, "26734", "79", "  12   Lê Lợi ", null);
        DeliveryKey b = DeliveryKey.of(CUSTOMER, "26734", "79", "12 lê lợi", "");
        assertThat(a).isEqualTo(b);
        assertThat(a.value()).isEqualTo(CUSTOMER + "|26734|79|12 lê lợi|");
        assertThat(DeliveryKey.of(OTHER, "26734", "79", "12 Lê Lợi", null)).isNotEqualTo(a);
        assertThat(DeliveryKey.of(CUSTOMER, "26734", "79", "14 Lê Lợi", null)).isNotEqualTo(a);
        assertThat(DeliveryKey.addressLine("12 Lê Lợi", null, "Phường Bến Nghé", "Hồ Chí Minh"))
                .isEqualTo("12 Lê Lợi, Phường Bến Nghé, Hồ Chí Minh");
    }

    @Test
    @DisplayName("off: a second customer, or the same customer at a second address, is LOAD_PLAN_CONSOLIDATION_OFF "
            + "naming the first shipment of the second key; one key passes")
    void off() {
        LoadPlan plan = plan(false);
        UUID s1 = UUID.randomUUID();
        UUID s2 = UUID.randomUUID();
        UUID s3 = UUID.randomUUID();
        Map<UUID, DeliveryKey> keys = new LinkedHashMap<>();
        keys.put(s1, DeliveryKey.of(CUSTOMER, "1", "79", "12 Lê Lợi", null));
        keys.put(s2, DeliveryKey.of(CUSTOMER, "1", "79", "12 LÊ LỢI", null));
        plan.requireOneDeliveryKey(keys);

        keys.put(s3, DeliveryKey.of(OTHER, "1", "79", "12 Lê Lợi", null));
        BusinessException mixed = catchThrowableOfType(BusinessException.class, () -> plan.requireOneDeliveryKey(keys));
        assertThat(mixed.errorCode()).isEqualTo(ErrorCode.LOAD_PLAN_CONSOLIDATION_OFF);
        assertThat(mixed.fieldErrors()).singleElement().satisfies(e -> {
            assertThat(e.field()).isEqualTo("shipmentIds");
            assertThat(e.message()).isEqualTo(s3.toString());
        });
        assertThat(mixed.messageKey()).isEqualTo("refusal.loadPlan.consolidationOff");

        keys.put(s3, DeliveryKey.of(CUSTOMER, "1", "79", "99 Hai Bà Trưng", null));
        assertThat(catchThrowableOfType(BusinessException.class, () -> plan.requireOneDeliveryKey(keys)).errorCode())
                .as("the same customer at another address").isEqualTo(ErrorCode.LOAD_PLAN_CONSOLIDATION_OFF);
    }

    @Test
    @DisplayName("on: any mix, as before the switch; the snapshot survives a restore")
    void on() {
        LoadPlan plan = plan(true);
        plan.requireOneDeliveryKey(Map.of(UUID.randomUUID(), DeliveryKey.of(CUSTOMER, "1", "79", "a", null),
                UUID.randomUUID(), DeliveryKey.of(OTHER, "2", "01", "b", null)));
        assertThat(LoadPlan.restore(plan.snapshot()).consolidationAllowed()).isTrue();
        assertThat(LoadPlan.restore(plan(false).snapshot()).consolidationAllowed()).isFalse();
    }
}
