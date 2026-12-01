package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierPickupPointJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierServiceCodeJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierBookingJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierServiceCodeJpaRepository;
import com.stockflow.order.spi.QuoteFreightPricing;
import com.stockflow.order.spi.QuoteFreightPricing.CarrierPriceMissing;
import com.stockflow.order.spi.QuoteFreightPricing.PriceSource;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Fulfillment's price of a quote's delivery batches (VC-5; HOP-DONG-API §1.3): the carrier's estimate when the route
 * allows it, the rental price with its reason otherwise, one carrier call for every batch, VAT split off, and the order
 * time of tomorrow 09:00 in Vietnam.
 */
class QuoteFreightPricingServiceTest {

    /** 2026-12-01 20:30 in Vietnam: tomorrow 09:00 there is 2026-12-02T02:00Z. */
    private static final Instant NOW = Instant.parse("2026-12-01T13:30:00Z");
    private static final UUID WAREHOUSE = UUID.randomUUID();
    private static final UUID TRUCK_2T = UUID.randomUUID();
    private static final UUID TRUCK_5T = UUID.randomUUID();

    private final QuoteShippingEstimator estimator = mock(QuoteShippingEstimator.class);
    private final CarrierJpaRepository carriers = mock(CarrierJpaRepository.class);
    private final CarrierBookingJpaRepository bookings = mock(CarrierBookingJpaRepository.class);
    private final CarrierServiceCodeJpaRepository serviceCodes = mock(CarrierServiceCodeJpaRepository.class);
    private final CarrierEstimates estimates = mock(CarrierEstimates.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final CarrierJpaEntity ahamove = mock(CarrierJpaEntity.class);
    private final CarrierPickupPointJpaEntity pickup = mock(CarrierPickupPointJpaEntity.class);

    private QuoteFreightPricingService service(boolean fake) {
        return new QuoteFreightPricingService(estimator, carriers, bookings, serviceCodes, estimates, fake,
                Clock.fixed(NOW, ZoneOffset.UTC), transactions);
    }

    @BeforeEach
    void anApiCarrierPickingUpInHoChiMinhCity() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        UUID carrierId = UUID.randomUUID();
        when(ahamove.getId()).thenReturn(carrierId);
        when(ahamove.getCode()).thenReturn("AHAMOVE");
        when(ahamove.isActive()).thenReturn(true);
        when(ahamove.getConnectionType()).thenReturn("API_BOOKING");
        when(ahamove.getApiEnvironment()).thenReturn("STAGING");
        when(carriers.findAll()).thenReturn(List.of(ahamove));
        when(pickup.getProvinceCode()).thenReturn("79");
        when(pickup.getAddress()).thenReturn("1 Kho, Thu Duc");
        when(bookings.pickupPoint(carrierId, WAREHOUSE)).thenReturn(Optional.of(pickup));
        CarrierServiceCodeJpaEntity code5t = mock(CarrierServiceCodeJpaEntity.class);
        when(code5t.getProvinceCode()).thenReturn("79");
        when(code5t.getVehicleTypeId()).thenReturn(TRUCK_5T);
        when(code5t.getServiceCode()).thenReturn("SGN-TRUCK-5T");
        when(serviceCodes.findByCarrierIdOrderByProvinceCodeAscServiceCodeAsc(carrierId)).thenReturn(List.of(code5t));
        when(estimator.estimate(anyList())).thenReturn(List.of(option(TRUCK_5T, "TRUCK_5T", 1, "1500000"),
                option(TRUCK_2T, "TRUCK_2T", 3, "600000")));
    }

    private static VehicleOption option(UUID type, String code, int vehicles, String rental) {
        return new VehicleOption(type, code, code, vehicles, 80, 0, rental == null ? null : new BigDecimal(rental),
                rental == null ? null : "VND", false, false);
    }

    private static QuoteFreightPricing.Route route(String province, boolean address) {
        return new QuoteFreightPricing.Route(WAREHOUSE, province, address ? new QuoteFreightPricing.DropOff(
                "12 Le Loi, Phuong Ben Nghe, " + province, "Nguyen Van A", "0901234567", null) : null, "QT-1");
    }

    private static QuoteFreightPricing.Batch batch(int no, int a, int b) {
        return new QuoteFreightPricing.Batch(no, List.of(
                new QuoteShippingEstimator.Carton("A", 500, 400, 400, new BigDecimal("8"), a),
                new QuoteShippingEstimator.Carton("B", 600, 400, 500, new BigDecimal("10"), b)));
    }

    private void carrierAnswers(CarrierBookingGateway.ServiceEstimate... estimate) {
        when(estimates.estimate(eq(ahamove), anyList(), anyList(), any(), isNull()))
                .thenReturn(new CarrierEstimates.Result(List.of(estimate), null));
    }

    private static CarrierBookingGateway.ServiceEstimate priced(String code, String total, String vat) {
        return new CarrierBookingGateway.ServiceEstimate(code, new BigDecimal(total), null, null, null,
                vat == null ? null : new BigDecimal(vat), null, null, null, null, null);
    }

    @Test
    @DisplayName("intra-province with a mapped code: the carrier's price without its VAT, one call for every batch, "
            + "identical batches planned once, ordered for tomorrow 09:00 in Vietnam")
    void intraProvinceIsPricedByTheCarrier() {
        carrierAnswers(priced("SGN-TRUCK-5T", "1620000", "120000"));

        QuoteFreightPricing.Answer answer = service(false).price(route("79", true),
                List.of(batch(1, 150, 60), batch(2, 150, 40), batch(3, 150, 60)));

        assertThat(answer.routeKind()).isEqualTo("INTRA_PROVINCE");
        assertThat(answer.pickupProvinceCode()).isEqualTo("79");
        assertThat(answer.carrierOrderTime()).isEqualTo(Instant.parse("2026-12-02T02:00:00Z"));
        verify(estimator, times(2)).estimate(anyList());   // batches 1 and 3 are the same cartons
        verify(estimates, times(1)).estimate(eq(ahamove), anyList(), eq(List.of("SGN-TRUCK-5T")),
                eq(Instant.parse("2026-12-02T02:00:00Z")), isNull());
        assertThat(answer.batches()).hasSize(3).allSatisfy(b -> {
            assertThat(b.priceSource()).isEqualTo(PriceSource.AHAMOVE_ESTIMATE);
            assertThat(b.carrierPriceMissing()).isNull();
            assertThat(b.chosen().code()).isEqualTo("TRUCK_5T");
            assertThat(b.unitPriceInclVat()).isEqualByComparingTo("1620000");
            assertThat(b.unitVat()).isEqualByComparingTo("120000");
            assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1500000");
            assertThat(b.costExclVat()).isEqualByComparingTo("1500000");
            assertThat(b.serviceCode()).isEqualTo("SGN-TRUCK-5T");
            assertThat(b.carrierCode()).isEqualTo("AHAMOVE");
            assertThat(b.carrierEnvironment()).isEqualTo("STAGING");
            assertThat(b.notPriced()).isNull();
        });
        assertThat(answer.batches()).extracting(QuoteFreightPricing.BatchPrice::batchNo).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("fake mode: the fake Ahamove's formula is still the carrier's price, labelled FAKE; no VAT counts 0")
    void fakeMode() {
        carrierAnswers(priced("SGN-TRUCK-5T", "1000000", null));

        QuoteFreightPricing.BatchPrice price = service(true).price(route("79", true), List.of(batch(1, 10, 0)))
                .batches().getFirst();

        assertThat(price.carrierEnvironment()).isEqualTo("FAKE");
        assertThat(price.unitVat()).isEqualByComparingTo("0");
        assertThat(price.unitPriceExclVat()).isEqualByComparingTo("1000000");
    }

    @Test
    @DisplayName("every reason the carrier does not price falls back to the rental price, with the reason and no "
            + "carrier environment: no address, no API carrier, no pickup point, another province, no service code")
    void fallbacks() {
        QuoteFreightPricing.BatchPrice noAddress = service(false).price(route("79", false),
                List.of(batch(1, 10, 0))).batches().getFirst();
        assertThat(noAddress.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_ADDRESS);
        assertThat(noAddress.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(noAddress.unitPriceExclVat()).isEqualByComparingTo("1500000");
        assertThat(noAddress.unitPriceInclVat()).isNull();
        assertThat(noAddress.carrierEnvironment()).isNull();

        QuoteFreightPricing.Answer inter = service(false).price(route("01", true), List.of(batch(1, 10, 0)));
        assertThat(inter.routeKind()).isEqualTo("INTER_PROVINCE");
        assertThat(inter.batches().getFirst().carrierPriceMissing()).isEqualTo(CarrierPriceMissing.INTER_PROVINCE);

        // The cheapest type has no service code: its rental price, NO_SERVICE_CODE (the carrier was asked for the
        // other candidate's code in the same one call).
        carrierAnswers(priced("SGN-TRUCK-5T", "1620000", "120000"));
        when(estimator.estimate(anyList())).thenReturn(List.of(option(TRUCK_2T, "TRUCK_2T", 3, "600000"),
                option(TRUCK_5T, "TRUCK_5T", 1, "1500000")));
        QuoteFreightPricing.BatchPrice unmapped = service(false).price(route("79", true), List.of(batch(1, 10, 0)))
                .batches().getFirst();
        assertThat(unmapped.chosen().code()).isEqualTo("TRUCK_2T");
        assertThat(unmapped.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_SERVICE_CODE);
        assertThat(unmapped.costExclVat()).isEqualByComparingTo("1800000");

        when(bookings.pickupPoint(any(), any())).thenReturn(Optional.empty());
        assertThat(service(false).price(route("79", true), List.of(batch(1, 10, 0))).batches().getFirst()
                .carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_PICKUP_POINT);

        when(ahamove.getConnectionType()).thenReturn("MANUAL");
        assertThat(service(false).price(route("79", true), List.of(batch(1, 10, 0))).batches().getFirst()
                .carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_API_CARRIER);
        verify(estimates, times(1)).estimate(any(), anyList(), anyList(), any(), any());
    }

    @Test
    @DisplayName("a carrier that does not answer, or whose key cannot be opened, is the rental price with "
            + "CARRIER_NO_ANSWER - never an error (O-19)")
    void noAnswer() {
        when(estimates.estimate(eq(ahamove), anyList(), anyList(), any(), isNull())).thenReturn(
                new CarrierEstimates.Result(List.of(), new CarrierBookingGateway.CarrierCallFailed(false, null,
                        "timeout")));
        QuoteFreightPricing.BatchPrice silent = service(false).price(route("79", true), List.of(batch(1, 10, 0)))
                .batches().getFirst();
        assertThat(silent.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(silent.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_NO_ANSWER);
        assertThat(silent.carrierCode()).isEqualTo("AHAMOVE");
        assertThat(silent.carrierEnvironment()).as("not the carrier's price").isNull();

        when(estimates.estimate(eq(ahamove), anyList(), anyList(), any(), isNull()))
                .thenThrow(new BusinessException(ErrorCode.SECRETS_UNAVAILABLE));
        assertThat(service(false).price(route("79", true), List.of(batch(1, 10, 0))).batches().getFirst()
                .carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_NO_ANSWER);
    }

    @Test
    @DisplayName("a refused code passes to the next type (O-2); with no carrier price at all, the first rental price "
            + "with CARRIER_REFUSED and the carrier's code")
    void refusedCode() {
        CarrierServiceCodeJpaEntity code2t = mock(CarrierServiceCodeJpaEntity.class);
        when(code2t.getProvinceCode()).thenReturn("79");
        when(code2t.getVehicleTypeId()).thenReturn(TRUCK_2T);
        when(code2t.getServiceCode()).thenReturn("SGN-TRUCK-2T");
        CarrierServiceCodeJpaEntity code5t = mock(CarrierServiceCodeJpaEntity.class);
        when(code5t.getProvinceCode()).thenReturn("79");
        when(code5t.getVehicleTypeId()).thenReturn(TRUCK_5T);
        when(code5t.getServiceCode()).thenReturn("SGN-TRUCK-5T");
        when(serviceCodes.findByCarrierIdOrderByProvinceCodeAscServiceCodeAsc(any())).thenReturn(List.of(code2t,
                code5t));
        carrierAnswers(CarrierBookingGateway.ServiceEstimate.refused("SGN-TRUCK-5T", "NOT_AVAILABLE", "no truck"),
                priced("SGN-TRUCK-2T", "660000", "60000"));
        QuoteFreightPricing.BatchPrice next = service(false).price(route("79", true), List.of(batch(1, 10, 0)))
                .batches().getFirst();
        assertThat(next.chosen().code()).isEqualTo("TRUCK_2T");
        assertThat(next.priceSource()).isEqualTo(PriceSource.AHAMOVE_ESTIMATE);
        assertThat(next.costExclVat()).isEqualByComparingTo("1800000");

        carrierAnswers(CarrierBookingGateway.ServiceEstimate.refused("SGN-TRUCK-5T", "NOT_AVAILABLE", "no truck"),
                CarrierBookingGateway.ServiceEstimate.refused("SGN-TRUCK-2T", "OUT_OF_AREA", "far"));
        QuoteFreightPricing.BatchPrice rental = service(false).price(route("79", true), List.of(batch(1, 10, 0)))
                .batches().getFirst();
        assertThat(rental.chosen().code()).isEqualTo("TRUCK_5T");
        assertThat(rental.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(rental.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_REFUSED);
        assertThat(rental.carrierRefusalCode()).isEqualTo("NOT_AVAILABLE");
        ArgumentCaptor<List<String>> codes = ArgumentCaptor.captor();
        verify(estimates, times(2)).estimate(eq(ahamove), anyList(), codes.capture(), any(), isNull());
        assertThat(codes.getValue()).containsExactlyInAnyOrder("SGN-TRUCK-5T", "SGN-TRUCK-2T");
    }

    @Test
    @DisplayName("not priced: every type timed out, no complete option with a price, too many cartons, no vehicle type")
    void notPriced() {
        when(estimator.estimate(anyList())).thenReturn(List.of(new VehicleOption(TRUCK_5T, "TRUCK_5T", "5t", 0, 0,
                10, null, null, true, true)));
        assertThat(service(false).price(route("79", true), List.of(batch(1, 10, 0))).batches().getFirst().notPriced())
                .isEqualTo(QuoteFreightPricing.NotPriced.TIMED_OUT);
        when(estimator.estimate(anyList())).thenReturn(List.of(option(TRUCK_5T, "TRUCK_5T", 1, null)));
        when(serviceCodes.findByCarrierIdOrderByProvinceCodeAscServiceCodeAsc(any())).thenReturn(List.of());
        QuoteFreightPricing.BatchPrice none = service(false).price(route("79", true), List.of(batch(1, 10, 0)))
                .batches().getFirst();
        assertThat(none.notPriced()).isEqualTo(QuoteFreightPricing.NotPriced.NO_PRICED_VEHICLE);
        assertThat(none.chosen()).isNull();
        assertThat(none.unitPriceExclVat()).isNull();
        when(estimator.estimate(anyList())).thenThrow(
                new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS));
        assertThat(service(false).price(route("79", true), List.of(batch(1, 10, 0))).batches().getFirst().notPriced())
                .isEqualTo(QuoteFreightPricing.NotPriced.TOO_MANY_CARTONS);
    }

    @Test
    @DisplayName("no batch to price still answers the route kind, and calls no carrier")
    void noBatch() {
        QuoteFreightPricing.Answer answer = service(false).price(route("79", true), List.of());
        assertThat(answer.routeKind()).isEqualTo("INTRA_PROVINCE");
        assertThat(answer.batches()).isEmpty();
        assertThat(answer.carrierOrderTime()).isNull();
        verify(estimates, never()).estimate(any(), anyList(), anyList(), any(), any());
    }
}
