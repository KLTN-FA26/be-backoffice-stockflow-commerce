package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link CostSheet} of a pricing request (V20270421000300): one cost at 1 carton, kept to its request. */
class CostSheetRequestTest {

    static final Instant NOW = PricingRequestTest.NOW;
    static final LocalDate TODAY = LocalDate.of(2026, 12, 21);
    static final UUID REQUEST = Identifiers.newId();
    static final UUID ACCOUNTANT = Identifiers.newId();

    static CostSheet.Entry entry(List<CostBreak> breaks) {
        return new CostSheet.Entry(Identifiers.newId(), "SKU-A", Identifiers.newId(), TODAY, TODAY.plusMonths(3),
                breaks, null, null, ACCOUNTANT, NOW);
    }

    static CostSheet requestSheet() {
        return CostSheet.enterForRequest(Identifiers.newId(),
                entry(List.of(new CostBreak(1, BigDecimal.valueOf(1_200)))), REQUEST);
    }

    @Test
    void aRequestsSheetHasOneBreakAtOneCarton() {
        CostSheet sheet = requestSheet();

        assertThat(sheet.origin()).isEqualTo(CostSheet.Origin.ENTERED);
        assertThat(sheet.pricingRequestId()).isEqualTo(REQUEST);
        assertThat(sheet.status()).isEqualTo(CostSheet.Status.ACTIVE);

        assertThatThrownBy(() -> CostSheet.enterForRequest(Identifiers.newId(), entry(List.of(
                new CostBreak(1, BigDecimal.valueOf(1_200)), new CostBreak(50, BigDecimal.valueOf(1_100)))),
                REQUEST))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.COST_SHEET_BREAKS_INVALID));
        assertThatThrownBy(() -> CostSheet.enterForRequest(Identifiers.newId(),
                entry(List.of(new CostBreak(10, BigDecimal.valueOf(1_200)))), REQUEST))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.COST_SHEET_BREAKS_INVALID));
    }

    @Test
    void aReusedSheetKeepsTheCostAndLastDayUnderTheNewRequest() {
        CostSheet earlier = requestSheet();
        UUID later = Identifiers.newId();

        CostSheet reused = earlier.reusedFor(Identifiers.newId(), later, NOW.plusSeconds(86_400));

        assertThat(reused.origin()).isEqualTo(CostSheet.Origin.REUSED);
        assertThat(reused.enteredBy()).isNull();
        assertThat(reused.sourceSheetId()).isEqualTo(earlier.id());
        assertThat(reused.pricingRequestId()).isEqualTo(later);
        assertThat(reused.validUntil()).isEqualTo(earlier.validUntil());
        assertThat(reused.validFrom()).isEqualTo(TODAY.plusDays(1));
        assertThat(reused.breaks()).isEqualTo(earlier.breaks());
        assertThatThrownBy(() -> earlier.reusedFor(Identifiers.newId(), REQUEST, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aSkuLevelSheetNeverSupersedesARequestsSheet() {
        CostSheet requestSheet = requestSheet();
        CostSheet skuLevel = CostSheet.enter(Identifiers.newId(), new CostSheet.Entry(requestSheet.customerSkuId(),
                "SKU-A", requestSheet.customerId(), TODAY, TODAY.plusMonths(3),
                List.of(new CostBreak(1, BigDecimal.valueOf(1_000))), null, null, ACCOUNTANT, NOW));

        assertThatThrownBy(() -> requestSheet.supersede(skuLevel, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> requestSheet.copiedFor(Identifiers.newId(), Identifiers.newId(), "SKU-A2",
                requestSheet.customerId(), Identifiers.newId(), NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThat(skuLevel.pricingRequestId()).isNull();
    }
}
