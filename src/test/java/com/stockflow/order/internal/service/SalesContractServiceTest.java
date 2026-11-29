package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * HOP-DONG-API-2 CT2 (QUYET-DINH C1): the contract shows the deliveries its order's quote planned, and warns Sales - only
 * on a DRAFT, only in the staff view - when the schedule has another number of batches. A warning, never a refusal.
 */
class SalesContractServiceTest {

    @Test
    @DisplayName("a DRAFT whose schedule differs from the plan warns; equal, no plan, or sent - no warning")
    void theWarningIsOnlyForADraftThatDiffers() {
        assertThat(SalesContractService.scheduleWarning(SalesContractStatus.DRAFT, 3, 1))
                .isEqualTo(new SalesContracts.ScheduleWarning(3, 1));
        assertThat(SalesContractService.scheduleWarning(SalesContractStatus.DRAFT, 1, 2))
                .isEqualTo(new SalesContracts.ScheduleWarning(1, 2));
        assertThat(SalesContractService.scheduleWarning(SalesContractStatus.DRAFT, 2, 2)).as("equal").isNull();
        assertThat(SalesContractService.scheduleWarning(SalesContractStatus.DRAFT, null, 2)).as("no plan").isNull();
        for (SalesContractStatus status : SalesContractStatus.values()) {
            if (status != SalesContractStatus.DRAFT) {
                assertThat(SalesContractService.scheduleWarning(status, 3, 1)).as(status.name()).isNull();
            }
        }
    }

    @Test
    @DisplayName("the customer's copy keeps the planned deliveries and never carries the warning")
    void theCustomerReadsThePlanNotTheWarning() {
        SalesContracts.ContractView staff = view(3, new SalesContracts.ScheduleWarning(3, 1));
        SalesContract sent = mock(SalesContract.class);
        when(sent.status()).thenReturn(SalesContractStatus.SENT);

        SalesContracts.ContractView mine = SalesContractService.portalCopy(staff, sent);

        assertThat(mine.plannedDeliveryBatches()).isEqualTo(3);
        assertThat(mine.scheduleWarning()).isNull();
        assertThat(view(null, null).plannedDeliveryBatches()).as("an order no quote planned").isNull();
    }

    @Test
    @DisplayName("the signatures filled in later keep the plan and the warning")
    void theSignaturesKeepThePlan() {
        SalesContracts.ContractView signed = view(2, new SalesContracts.ScheduleWarning(2, 1))
                .withSignatures(null, null, "ABC123");
        assertThat(signed.plannedDeliveryBatches()).isEqualTo(2);
        assertThat(signed.scheduleWarning()).isEqualTo(new SalesContracts.ScheduleWarning(2, 1));
        assertThat(signed.verificationCode()).isEqualTo("ABC123");
    }

    private static SalesContracts.ContractView view(Integer planned, SalesContracts.ScheduleWarning warning) {
        SalesContracts.Party party = new SalesContracts.Party("A", "0312345678", "1 Le Loi", "B", "Giám đốc");
        return new SalesContracts.ContractView(UUID.randomUUID(), "HD-1", UUID.randomUUID(), "SO-1", "SENT", party,
                party, 2, new SalesContracts.Totals(BigDecimal.TEN, BigDecimal.ONE, BigDecimal.valueOf(11), "VND"),
                List.of(), List.of(), Instant.now(), UUID.randomUUID(), null, null, null, null, null, null, null, null,
                1, null, 14, false, "NONE", null, 1, LocalDate.now(), false, null, null, null, null, null, null, null,
                false, "NONE", null, null, true, true, null, null, null, planned, warning);
    }
}
