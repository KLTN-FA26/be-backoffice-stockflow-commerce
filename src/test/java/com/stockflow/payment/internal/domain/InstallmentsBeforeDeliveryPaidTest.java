package com.stockflow.payment.internal.domain;

import com.stockflow.payment.api.InstallmentsBeforeDelivery.Due;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SOAT-CODE-4, unconfirmed point 1: the order's progress counts an installment before delivery as paid by its status
 * ({@link Due#paid}), while the handover weighs what it still owes. The two never disagree: an installment that owes
 * nothing is PAID (paid something) or CANCELLED (paid nothing - and the progress reads no cancelled installment), never
 * one still waiting. {@code ck_installment_status_facts} says the same in the table: NOT_DUE, DUE and PARTIALLY_PAID
 * all require {@code paid_amount + reduced_amount < amount}.
 */
class InstallmentsBeforeDeliveryPaidTest {

    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID BATCH = UUID.randomUUID();
    private static final Instant AT = Instant.parse("2026-12-10T03:00:00Z");

    private static Installment beforeDelivery(long amount) {
        return Installment.open(UUID.randomUUID(), UUID.randomUUID(), ORDER, UUID.randomUUID(), "HD-20261201-000001-1",
                "SO-20261201-000001", 2, "Đợt 2", InstallmentMilestone.BEFORE_DELIVERY, BATCH, 1,
                BigDecimal.valueOf(amount), "VND", null);
    }

    private static Due due(Installment installment) {
        return new Due(BATCH, "BEFORE_DELIVERY", installment.status().name(), installment.dueDate(),
                installment.paidAt());
    }

    @Test
    @DisplayName("paid in part and the rest taken off by a closure: PAID, so the progress reads it paid")
    void reducedToWhatWasPaid() {
        Installment installment = beforeDelivery(500);
        installment.pay(BigDecimal.valueOf(200), AT);
        installment.reduce(BigDecimal.valueOf(300), AT);

        assertThat(installment.outstanding()).isEqualByComparingTo("0");
        assertThat(installment.status()).isEqualTo(InstallmentStatus.PAID);
        assertThat(due(installment).paid()).isTrue();
        assertThat(due(installment).paidAt()).isEqualTo(AT);
    }

    @Test
    @DisplayName("nothing paid and all of it taken off: CANCELLED, which the progress does not read at all")
    void reducedToNothing() {
        Installment installment = beforeDelivery(500);
        installment.reduce(BigDecimal.valueOf(500), AT);

        assertThat(installment.status()).isEqualTo(InstallmentStatus.CANCELLED);
        assertThat(installment.outstanding()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("still owing: not paid, whatever was paid or taken off")
    void stillOwing() {
        Installment installment = beforeDelivery(500);
        installment.pay(BigDecimal.valueOf(200), AT);
        installment.reduce(BigDecimal.valueOf(100), AT);

        assertThat(installment.outstanding()).isEqualByComparingTo("200");
        assertThat(due(installment).paid()).isFalse();
    }
}
