package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierPickupPointJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierServiceCodeJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierBookingJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierServiceCodeJpaRepository;
import com.stockflow.order.spi.QuoteFreightPricing.Answer;
import com.stockflow.order.spi.QuoteFreightPricing.Batch;
import com.stockflow.order.spi.QuoteFreightPricing.BatchPrice;
import com.stockflow.order.spi.QuoteFreightPricing.CarrierPriceMissing;
import com.stockflow.order.spi.QuoteFreightPricing.DropOff;
import com.stockflow.order.spi.QuoteFreightPricing.NotPriced;
import com.stockflow.order.spi.QuoteFreightPricing.PriceSource;
import com.stockflow.order.spi.QuoteFreightPricing.Route;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.order.spi.QuoteShippingEstimator.Carton;
import com.stockflow.order.spi.QuoteShippingEstimator.VehicleOption;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The vehicle budget of a quote's delivery batches (HOP-DONG-API §1.3, VC-5): the rental catalogue chooses the
 * vehicle - the first candidate, the one the planner will plan - the carrier prices it when the route allows (VAT
 * split off), its own rental price otherwise, with the reason recorded, never another type's carrier price (review fix
 * 2026-12-01, replacing O-2); one carrier call for the whole estimate, at tomorrow 09:00 in Vietnam, never inside a
 * transaction; identical batches planned once, on one bound shared by every call, within a deadline, at most a few
 * compositions per call, the caller's MDC carried. The planner and the carrier are fakes: what is proved is how the
 * service drives them.
 */
class QuoteFreightPricingServiceTest {

    private static final UUID WAREHOUSE = UUID.randomUUID();
    private static final String HCM = "79";
    private static final String HANOI = "01";
    /** 20:30 UTC on 1 December is 03:30 on 2 December in Vietnam: "tomorrow" there is 3 December. */
    private static final Instant NOW = Instant.parse("2026-12-01T20:30:00Z");
    private static final Instant TOMORROW_9_VN = Instant.parse("2026-12-03T02:00:00Z");

    private final CarrierJpaRepository carriers = mock(CarrierJpaRepository.class);
    private final CarrierBookingJpaRepository bookings = mock(CarrierBookingJpaRepository.class);
    private final CarrierServiceCodeJpaRepository serviceCodes = mock(CarrierServiceCodeJpaRepository.class);
    private final CarrierEstimates estimates = mock(CarrierEstimates.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    private final List<CarrierJpaEntity> carrierRows = new ArrayList<>();
    private final List<CarrierPickupPointJpaEntity> points = new ArrayList<>();
    private final List<CarrierServiceCodeJpaEntity> codes = new ArrayList<>();
    /** Every set of cartons the planner was asked. */
    private final List<List<Carton>> planned = Collections.synchronizedList(new ArrayList<>());
    /** The planner's answer for a set of cartons. */
    private Function<List<Carton>, List<VehicleOption>> planner;
    private final AtomicBoolean readInTransaction = new AtomicBoolean();
    private final AtomicBoolean carrierAskedInTransaction = new AtomicBoolean();

    private VehicleTypeJpaEntity truck5;
    private VehicleTypeJpaEntity truck8;
    private CarrierJpaEntity aha;
    private QuoteShippingEstimator estimator;
    private QuoteFreightPricingService service;

    @BeforeEach
    void aWorld() {
        when(transactions.getTransaction(any())).thenAnswer(call -> {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            return mock(TransactionStatus.class);
        });
        doAnswer(call -> {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            return null;
        }).when(transactions).commit(any());
        doAnswer(call -> {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            return null;
        }).when(transactions).rollback(any());

        when(carriers.findAll()).thenAnswer(call -> {
            readInTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            return List.copyOf(carrierRows);
        });
        when(bookings.pickupPoint(any(), any())).thenAnswer(call -> points.stream()
                .filter(p -> p.getCarrierId().equals(call.getArgument(0))
                        && p.getWarehouseId().equals(call.getArgument(1)))
                .findFirst());
        when(serviceCodes.findByCarrierIdOrderByProvinceCodeAscServiceCodeAsc(any())).thenAnswer(call -> codes.stream()
                .filter(c -> c.getCarrierId().equals(call.getArgument(0))).toList());

        truck5 = type("TRUCK_5T", "1400000");
        truck8 = type("TRUCK_8T", "2000000");
        aha = apiCarrier("AHA");
        points.add(pickup(aha, HCM));
        codes.add(code(aha, truck5, HCM, "SGN-TRUCK-500"));
        codes.add(code(aha, truck8, HCM, "SGN-TRUCK-800"));
        planner = cartons -> List.of(option(truck5, 1));

        estimator = cartons -> {
            planned.add(cartons);
            return planner.apply(cartons);
        };
        service = service(false);
    }

    @AfterEach
    void noTransactionLeft() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    // ------------------------------------------------------------------------------------------------------ fixtures

    private QuoteFreightPricingService service(boolean fakeCarrier) {
        return new QuoteFreightPricingService(estimator, carriers, bookings, serviceCodes, estimates, fakeCarrier,
                Clock.fixed(NOW, ZoneOffset.UTC), transactions);
    }

    private static VehicleTypeJpaEntity type(String code, String rentalPrice) {
        VehicleTypeJpaEntity t = new VehicleTypeJpaEntity(UUID.randomUUID(), code);
        t.apply("Truck " + code, "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("5000"), 10,
                rentalPrice == null ? null : new BigDecimal(rentalPrice), "ACTIVE");
        return t;
    }

    private CarrierJpaEntity apiCarrier(String code) {
        CarrierJpaEntity c = new CarrierJpaEntity(UUID.randomUUID(), code);
        c.connect("API_BOOKING", false, null, null, null, null, "STAGING", "account", "sealed-key", Map.of());
        carrierRows.add(c);
        return c;
    }

    private static CarrierPickupPointJpaEntity pickup(CarrierJpaEntity carrier, String province) {
        return new CarrierPickupPointJpaEntity(UUID.randomUUID(), carrier.getId(), WAREHOUSE, province,
                "1 Kho Street, Thu Duc, HCM", "Kho HCM", "0900000000");
    }

    private static CarrierServiceCodeJpaEntity code(CarrierJpaEntity carrier, VehicleTypeJpaEntity type,
                                                    String province, String serviceCode) {
        return new CarrierServiceCodeJpaEntity(UUID.randomUUID(), carrier.getId(), type.getId(), province, "SGN",
                serviceCode);
    }

    private static VehicleOption option(VehicleTypeJpaEntity type, int vehicles) {
        return new VehicleOption(type.getId(), type.getCode(), type.getName(), vehicles, 80, 0,
                type.getRentalPrice(), type.getRentalPrice() == null ? null : "VND", false, false);
    }

    private static VehicleOption incomplete(VehicleTypeJpaEntity type) {
        return new VehicleOption(type.getId(), type.getCode(), type.getName(), 3, 100, 12, type.getRentalPrice(),
                "VND", false, false);
    }

    private static VehicleOption timedOut(VehicleTypeJpaEntity type) {
        return new VehicleOption(type.getId(), type.getCode(), type.getName(), 0, 0, 10, type.getRentalPrice(),
                "VND", true, true);
    }

    private static Carton carton(String sku, int count) {
        return new Carton(sku, 500, 400, 400, new BigDecimal("8.5"), count);
    }

    private static Batch batch(int no, Carton... cartons) {
        return new Batch(no, List.of(cartons));
    }

    private static Route intraProvince() {
        return new Route(WAREHOUSE, HCM, new DropOff("12 Le Loi, Ben Nghe, Ho Chi Minh", "Anh A", "0911111111", null),
                "QT-2026-0001");
    }

    private static Route draft() {
        return new Route(WAREHOUSE, HCM, null, "QUOTE-DRAFT");
    }

    private static CarrierBookingGateway.ServiceEstimate priced(String code, String total, String vat) {
        return new CarrierBookingGateway.ServiceEstimate(code, new BigDecimal(total), null, null, null,
                vat == null ? null : new BigDecimal(vat), null, null, null, null, null);
    }

    /** The carrier answers with these estimates, and notes whether it was asked inside a transaction. */
    private AtomicInteger carrierAnswers(CarrierEstimates.Result result) {
        AtomicInteger calls = new AtomicInteger();
        when(estimates.estimate(any(), any(), any(), any(), any())).thenAnswer(call -> {
            calls.incrementAndGet();
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                carrierAskedInTransaction.set(true);
            }
            return result;
        });
        return calls;
    }

    private static CarrierEstimates.Result answered(CarrierBookingGateway.ServiceEstimate... rows) {
        return new CarrierEstimates.Result(List.of(rows), null);
    }

    // ------------------------------------------------------------------------------------------- the carrier's price

    @Test
    @DisplayName("intra-province with a mapped code: the carrier's price, VAT split off, times the vehicles")
    @SuppressWarnings("unchecked")
    void intraProvinceTakesTheCarriersPriceWithoutVat() {
        planner = cartons -> List.of(option(truck5, 2), option(truck8, 1));
        carrierAnswers(answered(priced("SGN-TRUCK-500", "1620000", "120000"),
                priced("SGN-TRUCK-800", "2160000", "160000")));

        Answer answer = service.price(intraProvince(), List.of(batch(1, carton("A", 150), carton("B", 60))));

        assertThat(answer.routeKind()).isEqualTo("INTRA_PROVINCE");
        assertThat(answer.pickupProvinceCode()).isEqualTo(HCM);
        assertThat(answer.carrierOrderTime()).isEqualTo(TOMORROW_9_VN);
        BatchPrice b = answer.batches().getFirst();
        assertThat(b.batchNo()).isEqualTo(1);
        assertThat(b.notPriced()).isNull();
        assertThat(b.chosen().vehicleTypeId()).isEqualTo(truck5.getId());
        assertThat(b.chosen().vehicles()).isEqualTo(2);
        assertThat(b.priceSource()).isEqualTo(PriceSource.AHAMOVE_ESTIMATE);
        assertThat(b.carrierPriceMissing()).isNull();
        assertThat(b.carrierCode()).isEqualTo("AHA");
        assertThat(b.carrierEnvironment()).isEqualTo("STAGING");
        assertThat(b.serviceCode()).isEqualTo("SGN-TRUCK-500");
        assertThat(b.unitPriceInclVat()).isEqualByComparingTo("1620000");
        assertThat(b.unitVat()).isEqualByComparingTo("120000");
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1500000").hasScaleOf(4);
        assertThat(b.costExclVat()).isEqualByComparingTo("3000000");
        assertThat(b.options()).hasSize(2);

        ArgumentCaptor<List<CarrierBookingGateway.Stop>> stops = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<String>> asked = ArgumentCaptor.forClass(List.class);
        verify(estimates).estimate(eq(aha), stops.capture(), asked.capture(), eq(TOMORROW_9_VN), isNull());
        assertThat(asked.getValue()).as("the planned type's code only").containsExactly("SGN-TRUCK-500");
        assertThat(stops.getValue()).containsExactly(
                new CarrierBookingGateway.Stop("1 Kho Street, Thu Duc, HCM", "Kho HCM", "0900000000", null, null),
                new CarrierBookingGateway.Stop("12 Le Loi, Ben Nghe, Ho Chi Minh", "Anh A", "0911111111",
                        "QT-2026-0001", null));
    }

    @Test
    @DisplayName("an answer without vat_fee counts the VAT as 0 (O-4)")
    void aMissingVatCountsAsZero() {
        carrierAnswers(answered(priced("SGN-TRUCK-500", "1500000", null)));

        BatchPrice b = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.priceSource()).isEqualTo(PriceSource.AHAMOVE_ESTIMATE);
        assertThat(b.unitVat()).isEqualByComparingTo("0");
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1500000");
    }

    @Test
    @DisplayName("fake mode: the fake Ahamove's formula is still the carrier's price, labelled FAKE")
    void fakeModeIsLabelledFake() {
        carrierAnswers(answered(priced("SGN-TRUCK-500", "1000000", null)));

        BatchPrice b = service(true).price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.priceSource()).isEqualTo(PriceSource.AHAMOVE_ESTIMATE);
        assertThat(b.carrierEnvironment()).isEqualTo("FAKE");
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1000000");
    }

    @Test
    @DisplayName("several eligible API carriers: the first by code (O-6)")
    void theFirstEligibleCarrierByCodeIsAsked() {
        CarrierJpaEntity zeta = apiCarrier("ZETA");
        carrierRows.remove(zeta);
        carrierRows.addFirst(zeta);
        points.add(pickup(zeta, HCM));
        codes.add(code(zeta, truck5, HCM, "Z-500"));
        carrierAnswers(answered(priced("SGN-TRUCK-500", "1620000", "120000")));

        service.price(intraProvince(), List.of(batch(1, carton("A", 10))));

        verify(estimates).estimate(eq(aha), any(), any(), any(), any());
    }

    // ------------------------------------------------------------------------------------------ the rental fallback

    @Test
    @DisplayName("a drop-off in another province: the rental price, INTER_PROVINCE, and the carrier is not asked")
    void interProvinceFallsBackToTheRentalPrice() {
        Route toHanoi = new Route(WAREHOUSE, HANOI, new DropOff("5 Trang Tien, Hoan Kiem, Ha Noi", "Chi B",
                "0922222222", null), "QT-2026-0002");

        Answer answer = service.price(toHanoi, List.of(batch(1, carton("A", 10))));

        assertThat(answer.routeKind()).isEqualTo("INTER_PROVINCE");
        assertThat(answer.pickupProvinceCode()).isEqualTo(HCM);
        assertThat(answer.carrierOrderTime()).isNull();
        BatchPrice b = answer.batches().getFirst();
        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.INTER_PROVINCE);
        assertThat(b.carrierCode()).isNull();
        assertThat(b.carrierEnvironment()).as("a rental price is no carrier's").isNull();
        assertThat(b.unitPriceInclVat()).isNull();
        assertThat(b.unitVat()).isNull();
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1400000");
        assertThat(b.costExclVat()).isEqualByComparingTo("1400000");
        verify(estimates, never()).estimate(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("no address: priced by province only, NO_ADDRESS, the carrier not asked")
    void noDropOffIsProvinceOnly() {
        Answer answer = service.price(draft(), List.of(batch(1, carton("A", 10))));

        assertThat(answer.routeKind()).isEqualTo("PROVINCE_ONLY");
        assertThat(answer.carrierOrderTime()).isNull();
        BatchPrice b = answer.batches().getFirst();
        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_ADDRESS);
        assertThat(b.serviceCode()).isNull();
        assertThat(b.carrierEnvironment()).isNull();
        assertThat(b.unitPriceInclVat()).isNull();
        verify(estimates, never()).estimate(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("no active API carrier, no pickup point at the warehouse, an unmapped type: each its own reason")
    void theCarriersAbsenceIsRecordedByItsReason() {
        VehicleTypeJpaEntity unmapped = type("TRUCK_15T", "4000000");
        planner = cartons -> List.of(option(unmapped, 1));
        BatchPrice noCode = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();
        assertThat(noCode.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_SERVICE_CODE);
        assertThat(noCode.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        verify(estimates, never()).estimate(any(), any(), any(), any(), any());

        points.clear();
        Answer noPoint = service.price(intraProvince(), List.of(batch(1, carton("A", 10))));
        assertThat(noPoint.batches().getFirst().carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_PICKUP_POINT);
        assertThat(noPoint.pickupProvinceCode()).isNull();
        assertThat(noPoint.routeKind()).as("no pickup point: the route is not known to leave the province")
                .isEqualTo("UNKNOWN");

        aha.apply("AHA", "Ahamove", null, null, "INACTIVE");
        Answer noCarrier = service.price(intraProvince(), List.of(batch(1, carton("A", 10))));
        assertThat(noCarrier.batches().getFirst().carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_API_CARRIER);
        assertThat(noCarrier.routeKind()).isEqualTo("UNKNOWN");
    }

    @Test
    @DisplayName("the cheapest type has no service code: its rental price, NO_SERVICE_CODE - never the next type's "
            + "carrier price, and the carrier is not asked for a type that will not be planned")
    void anUnmappedCheapestTypeTakesItsRentalPrice() {
        VehicleTypeJpaEntity truck2 = type("TRUCK_2T", "600000");
        planner = cartons -> List.of(option(truck2, 3), option(truck5, 1));
        AtomicInteger calls = carrierAnswers(answered(priced("SGN-TRUCK-500", "1620000", "120000")));

        BatchPrice b = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.chosen().vehicleTypeId()).isEqualTo(truck2.getId());
        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_SERVICE_CODE);
        assertThat(b.costExclVat()).isEqualByComparingTo("1800000");
        assertThat(calls).hasValue(0);
    }

    @Test
    @DisplayName("the carrier does not answer: the rental price with CARRIER_NO_ANSWER, never an error (O-19)")
    void noAnswerFallsBackToTheRentalPrice() {
        carrierAnswers(new CarrierEstimates.Result(List.of(),
                new CarrierBookingGateway.CarrierCallFailed(false, null, "read timed out")));

        Answer answer = service.price(intraProvince(), List.of(batch(1, carton("A", 10))));

        BatchPrice b = answer.batches().getFirst();
        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_NO_ANSWER);
        assertThat(b.carrierCode()).isEqualTo("AHA");
        assertThat(b.carrierEnvironment()).as("not the carrier's price").isNull();
        assertThat(b.serviceCode()).isEqualTo("SGN-TRUCK-500");
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1400000");
        assertThat(answer.carrierOrderTime()).isEqualTo(TOMORROW_9_VN);
    }

    @Test
    @DisplayName("a carrier that cannot even be called (no API settings, secrets unavailable) is no answer, not an "
            + "error")
    void aCallThatCannotBeMadeIsNoAnswer() {
        when(estimates.estimate(any(), any(), any(), any(), any()))
                .thenThrow(new BusinessException(ErrorCode.CARRIER_NOT_API_BOOKING, "no API settings"));
        BatchPrice noSettings = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches()
                .getFirst();
        assertThat(noSettings.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(noSettings.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_NO_ANSWER);

        doThrow(new BusinessException(ErrorCode.SECRETS_UNAVAILABLE)).when(estimates)
                .estimate(any(), any(), any(), any(), any());
        assertThat(service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst()
                .carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_NO_ANSWER);
    }

    // ------------------------------------------------------------------------------------------------ refused codes

    @Test
    @DisplayName("a refused code: that candidate takes its rental price, with CARRIER_REFUSED and the carrier's code")
    void aRefusedCodeTakesTheRentalPriceWithTheCarriersCode() {
        carrierAnswers(answered(CarrierBookingGateway.ServiceEstimate.refused("SGN-TRUCK-500",
                "SERVICE_NOT_VALID_AT_PICKUP", "not served")));

        BatchPrice b = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_REFUSED);
        assertThat(b.carrierRefusalCode()).isEqualTo("SERVICE_NOT_VALID_AT_PICKUP");
        assertThat(b.chosen().vehicleTypeId()).isEqualTo(truck5.getId());
    }

    @Test
    @DisplayName("the whole call refused: every candidate CARRIER_REFUSED with the carrier's code")
    void aWholeCallRefusedCarriesItsCode() {
        carrierAnswers(new CarrierEstimates.Result(List.of(), new CarrierBookingGateway.CarrierCallFailed(true,
                "INVALID_FUTURE_ORDER_TIME", "too far ahead")));

        BatchPrice b = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_REFUSED);
        assertThat(b.carrierRefusalCode()).isEqualTo("INVALID_FUTURE_ORDER_TIME");
    }

    @Test
    @DisplayName("review fix 2026-12-01 (replaces O-2): the planned type's code refused - its own rental price with "
            + "CARRIER_REFUSED and the carrier's code, never the next type's carrier price")
    @SuppressWarnings("unchecked")
    void aRefusedCodeKeepsThePlannedTypeAtItsRentalPrice() {
        planner = cartons -> List.of(option(truck5, 1), option(truck8, 1));
        carrierAnswers(answered(CarrierBookingGateway.ServiceEstimate.refused("SGN-TRUCK-500", "NOT_AVAILABLE",
                "no truck"), priced("SGN-TRUCK-800", "2160000", "160000")));

        BatchPrice b = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.chosen().vehicleTypeId()).as("the truck the planner will plan").isEqualTo(truck5.getId());
        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_REFUSED);
        assertThat(b.carrierRefusalCode()).isEqualTo("NOT_AVAILABLE");
        assertThat(b.serviceCode()).isEqualTo("SGN-TRUCK-500");
        assertThat(b.costExclVat()).isEqualByComparingTo("1400000");
        ArgumentCaptor<List<String>> asked = ArgumentCaptor.forClass(List.class);
        verify(estimates).estimate(eq(aha), any(), asked.capture(), any(), isNull());
        assertThat(asked.getValue()).containsExactly("SGN-TRUCK-500");
    }

    @Test
    @DisplayName("review fix 2026-12-01: the planned type refused and without a rental price - NO_PRICED_VEHICLE, "
            + "never the next type's carrier price")
    void aRefusedCodeWithoutARentalPriceIsNotPriced() {
        VehicleTypeJpaEntity van = type("VAN_1T", null);
        VehicleTypeJpaEntity pickupTruck = type("PICKUP_2T", null);
        codes.add(code(aha, van, HCM, "SGN-VAN"));
        codes.add(code(aha, pickupTruck, HCM, "SGN-PICKUP"));
        planner = cartons -> List.of(option(van, 2), option(pickupTruck, 1));
        carrierAnswers(answered(CarrierBookingGateway.ServiceEstimate.refused("SGN-VAN", "OUT_OF_SERVICE", "no"),
                priced("SGN-PICKUP", "1080000", "80000")));

        BatchPrice b = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.notPriced()).isEqualTo(NotPriced.NO_PRICED_VEHICLE);
        assertThat(b.chosen()).isNull();
        assertThat(b.priceSource()).isNull();
    }

    @Test
    @DisplayName("review fix 2026-12-01: the planned type with no rental price but the carrier's price - the carrier's")
    void aPlannedTypeWithoutARentalPriceTakesTheCarriersPrice() {
        VehicleTypeJpaEntity van = type("VAN_1T", null);
        codes.add(code(aha, van, HCM, "SGN-VAN"));
        planner = cartons -> List.of(option(van, 2), option(truck5, 1));
        carrierAnswers(answered(priced("SGN-VAN", "540000", "40000"), priced("SGN-TRUCK-500", "1620000", "120000")));

        BatchPrice b = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.chosen().vehicleTypeId()).isEqualTo(van.getId());
        assertThat(b.priceSource()).isEqualTo(PriceSource.AHAMOVE_ESTIMATE);
        assertThat(b.costExclVat()).isEqualByComparingTo("1000000");
    }

    // ------------------------------------------------------------------------------------------ batches and plans

    @Test
    @DisplayName("one carrier call for every batch, asking the mapped code of every batch's planned type")
    void oneCarrierCallForManyBatches() {
        planner = cartons -> cartons.getFirst().count() > 100 ? List.of(option(truck8, 1), option(truck5, 2))
                : List.of(option(truck5, 1));
        AtomicInteger calls = carrierAnswers(answered(priced("SGN-TRUCK-500", "1620000", "120000"),
                priced("SGN-TRUCK-800", "2160000", "160000")));

        Answer answer = service.price(intraProvince(), List.of(batch(1, carton("A", 150)), batch(2, carton("A", 40)),
                batch(3, carton("A", 30)), batch(4, carton("A", 120))));

        assertThat(calls).hasValue(1);
        assertThat(answer.batches()).extracting(BatchPrice::batchNo).containsExactly(1, 2, 3, 4);
        assertThat(answer.batches()).extracting(BatchPrice::priceSource).containsOnly(PriceSource.AHAMOVE_ESTIMATE);
        assertThat(answer.batches().get(0).chosen().vehicleTypeId()).isEqualTo(truck8.getId());
        assertThat(answer.batches().get(0).costExclVat()).isEqualByComparingTo("2000000");
        assertThat(answer.batches().get(1).chosen().vehicleTypeId()).isEqualTo(truck5.getId());
        assertThat(answer.batches().get(1).costExclVat()).isEqualByComparingTo("1500000");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> asked = ArgumentCaptor.forClass(List.class);
        verify(estimates, times(1)).estimate(any(), any(), asked.capture(), any(), any());
        assertThat(asked.getValue()).containsExactlyInAnyOrder("SGN-TRUCK-500", "SGN-TRUCK-800");
    }

    @Test
    @DisplayName("identical batches are planned once, whatever order their cartons are listed in")
    void identicalBatchesArePlannedOnce() {
        carrierAnswers(answered(priced("SGN-TRUCK-500", "1620000", "120000")));

        Answer answer = service.price(intraProvince(), List.of(
                batch(1, carton("A", 150), carton("B", 50)),
                batch(2, carton("B", 50), carton("A", 150)),
                batch(3, carton("A", 150), carton("B", 49))));

        assertThat(planned).hasSize(2);
        assertThat(answer.batches()).hasSize(3);
        assertThat(answer.batches()).extracting(BatchPrice::costExclVat).allSatisfy(cost ->
                assertThat(cost).isEqualByComparingTo("1500000"));
    }

    @Test
    @DisplayName("a carton line with no carton in a batch is not planned: the batches are the same composition")
    void aZeroCountIsNotPlanned() {
        carrierAnswers(answered(priced("SGN-TRUCK-500", "1620000", "120000")));

        service.price(intraProvince(), List.of(batch(1, carton("A", 10), carton("B", 0)), batch(2, carton("A", 10))));

        assertThat(planned).hasSize(1);
        assertThat(planned.getFirst()).extracting(Carton::ref).containsExactly("A");
    }

    @Test
    @DisplayName("the order time is tomorrow 09:00 in Vietnam, whatever the hour in UTC")
    void theOrderTimeIsTomorrowNineInVietnam() {
        assertThat(service.orderTime()).isEqualTo(TOMORROW_9_VN);
        QuoteFreightPricingService lateEvening = new QuoteFreightPricingService(c -> List.of(), carriers, bookings,
                serviceCodes, estimates, false, Clock.fixed(Instant.parse("2026-12-01T16:59:00Z"), ZoneOffset.UTC),
                transactions);
        // 23:59 on 1 December in Vietnam: tomorrow is 2 December.
        assertThat(lateEvening.orderTime()).isEqualTo(Instant.parse("2026-12-02T02:00:00Z"));
    }

    @Test
    @DisplayName("no batch to price still answers the route kind, and calls no carrier")
    void noBatch() {
        Answer answer = service.price(intraProvince(), List.of());

        assertThat(answer.routeKind()).isEqualTo("INTRA_PROVINCE");
        assertThat(answer.batches()).isEmpty();
        assertThat(answer.carrierOrderTime()).isNull();
        verify(estimates, never()).estimate(any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------------------------------------------- not priced

    @Test
    @DisplayName("more than 3000 cartons in a batch: TOO_MANY_CARTONS, not planned; the other batches still priced")
    void aBatchAboveTheCapIsNotPlanned() {
        Answer answer = service.price(draft(),
                List.of(batch(1, carton("A", 2000), carton("B", 1001)), batch(2, carton("A", 10))));

        BatchPrice big = answer.batches().get(0);
        assertThat(big.notPriced()).isEqualTo(NotPriced.TOO_MANY_CARTONS);
        assertThat(big.chosen()).isNull();
        assertThat(big.priceSource()).isNull();
        assertThat(big.costExclVat()).isNull();
        assertThat(big.options()).isEmpty();
        assertThat(answer.batches().get(1).priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(planned).hasSize(1);
    }

    @Test
    @DisplayName("the planner's own cap refusal is TOO_MANY_CARTONS for the batch, not an error")
    void thePlannersCapIsTooManyCartons() {
        QuoteFreightPricingService capped = new QuoteFreightPricingService(c -> {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS, "cap");
        }, carriers, bookings, serviceCodes, estimates, false, Clock.fixed(NOW, ZoneOffset.UTC), transactions);

        assertThat(capped.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst().notPriced())
                .isEqualTo(NotPriced.TOO_MANY_CARTONS);
    }

    @Test
    @DisplayName("every option timed out: TIMED_OUT; complete options with no price at all: NO_PRICED_VEHICLE")
    void notPricedReasons() {
        planner = cartons -> List.of(timedOut(truck5), timedOut(truck8));
        assertThat(service.price(draft(), List.of(batch(1, carton("A", 10)))).batches().getFirst().notPriced())
                .isEqualTo(NotPriced.TIMED_OUT);

        planner = cartons -> List.of(incomplete(truck5), timedOut(truck8));
        assertThat(service.price(draft(), List.of(batch(1, carton("A", 10)))).batches().getFirst().notPriced())
                .isEqualTo(NotPriced.NO_PRICED_VEHICLE);

        VehicleTypeJpaEntity unpriced = type("VAN_1T", null);
        planner = cartons -> List.of(option(unpriced, 1));
        BatchPrice b = service.price(draft(), List.of(batch(1, carton("A", 10)))).batches().getFirst();
        assertThat(b.notPriced()).isEqualTo(NotPriced.NO_PRICED_VEHICLE);
        assertThat(b.options()).hasSize(1);
        assertThat(b.chosen()).isNull();
        assertThat(b.unitPriceExclVat()).isNull();
        assertThat(b.carrierPriceMissing()).isNull();
    }

    @Test
    @DisplayName("no active vehicle type: NO_VEHICLE_TYPE for the batch, not an error")
    void noVehicleType() {
        QuoteFreightPricingService none = new QuoteFreightPricingService(c -> {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE, "none");
        }, carriers, bookings, serviceCodes, estimates, false, Clock.systemUTC(), transactions);

        BatchPrice b = none.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.notPriced()).isEqualTo(NotPriced.NO_VEHICLE_TYPE);
        verify(estimates, never()).estimate(any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------- the shared bound, the deadline, the cap, the MDC

    private QuoteFreightPricingService bounded(int concurrent, java.time.Duration deadline, int maxCompositions) {
        return new QuoteFreightPricingService(estimator, carriers, bookings, serviceCodes, estimates, false,
                Clock.fixed(NOW, ZoneOffset.UTC), transactions,
                new QuoteFreightPricingProperties(concurrent, deadline, maxCompositions));
    }

    @Test
    @DisplayName("review fix 2026-12-01: one bound for every call - several calls at once never plan more compositions "
            + "together than the bound, a call of a single composition included")
    void oneBoundSharedByEveryCall() throws Exception {
        AtomicInteger now = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        planner = cartons -> {
            most.accumulateAndGet(now.incrementAndGet(), Math::max);
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                now.decrementAndGet();
            }
            return List.of(option(truck5, 1));
        };
        QuoteFreightPricingService shared = bounded(2, java.time.Duration.ofSeconds(20), 6);
        List<java.util.concurrent.Future<Answer>> calls = new ArrayList<>();
        try (var callers = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            for (int call = 0; call < 4; call++) {
                int base = call * 10;
                calls.add(callers.submit(() -> shared.price(draft(), List.of(batch(1, carton("A", base + 1)),
                        batch(2, carton("A", base + 2))))));
            }
            for (var call : calls) {
                assertThat(call.get().batches()).allSatisfy(b -> assertThat(b.notPriced()).isNull());
            }
        }
        assertThat(planned).hasSize(8);
        assertThat(most.get()).as("compositions planning at once, across 4 calls").isLessThanOrEqualTo(2);

        most.set(0);
        planned.clear();
        QuoteFreightPricingService single = bounded(1, java.time.Duration.ofSeconds(20), 6);
        try (var callers = java.util.concurrent.Executors.newFixedThreadPool(3)) {
            List<java.util.concurrent.Future<Answer>> one = new ArrayList<>();
            for (int call = 0; call < 3; call++) {
                int count = call + 1;
                one.add(callers.submit(() -> single.price(draft(), List.of(batch(1, carton("A", count))))));
            }
            for (var call : one) {
                call.get();
            }
        }
        assertThat(most.get()).as("single-composition calls go through the bound too").isEqualTo(1);
    }

    @Test
    @DisplayName("review fix 2026-12-01: past the call's deadline the batches still waiting or planning are "
            + "NOT_PRICED / TIMED_OUT, and the call returns at the deadline")
    void theDeadlineTimesOutWhatIsNotPlanned() {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        planner = cartons -> {
            try {
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of(option(truck5, 1));
        };
        QuoteFreightPricingService slow = bounded(1, java.time.Duration.ofMillis(300), 6);
        try {
            long start = System.nanoTime();
            Answer answer = slow.price(draft(), List.of(batch(1, carton("A", 1)), batch(2, carton("A", 2))));

            assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isLessThan(java.time.Duration.ofSeconds(3));
            assertThat(answer.batches()).extracting(BatchPrice::notPriced)
                    .containsExactly(NotPriced.TIMED_OUT, NotPriced.TIMED_OUT);
        } finally {
            release.countDown();
        }
        // The slots came back: a later call plans again.
        planner = cartons -> List.of(option(truck5, 1));
        assertThat(slow.price(draft(), List.of(batch(1, carton("A", 3)))).batches().getFirst().notPriced()).isNull();
    }

    @Test
    @DisplayName("review fix 2026-12-01: a call plans at most max-compositions distinct compositions; the batches of the "
            + "rest are NOT_PRICED / TOO_MANY_COMPOSITIONS, identical batches still sharing a plan")
    void tooManyCompositions() {
        QuoteFreightPricingService capped = bounded(2, java.time.Duration.ofSeconds(20), 2);

        Answer answer = capped.price(draft(), List.of(batch(1, carton("A", 1)), batch(2, carton("A", 2)),
                batch(3, carton("A", 1)), batch(4, carton("A", 3)), batch(5, carton("A", 4000))));

        assertThat(planned).hasSize(2);
        assertThat(answer.batches()).extracting(BatchPrice::notPriced).containsExactly(null, null, null,
                NotPriced.TOO_MANY_COMPOSITIONS, NotPriced.TOO_MANY_CARTONS);
    }

    @Test
    @DisplayName("review fix 2026-12-01: the waiters carry the caller's MDC, so their log lines keep the correlation id")
    void theCallersMdcIsCarried() {
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        planner = cartons -> {
            seen.add(org.slf4j.MDC.get("correlationId"));
            return List.of(option(truck5, 1));
        };
        org.slf4j.MDC.put("correlationId", "corr-42");
        try {
            service.price(draft(), List.of(batch(1, carton("A", 1)), batch(2, carton("A", 2))));
        } finally {
            org.slf4j.MDC.remove("correlationId");
        }
        assertThat(seen).containsExactly("corr-42", "corr-42");
    }

    // ----------------------------------------------------------------------------------------------- transactions

    @Test
    @DisplayName("the facts are read in a transaction, and the carrier is asked with none open")
    void noTransactionWhileTheCarrierIsAsked() {
        carrierAnswers(answered(priced("SGN-TRUCK-500", "1620000", "120000")));

        service.price(intraProvince(), List.of(batch(1, carton("A", 10)), batch(2, carton("A", 11))));

        assertThat(readInTransaction).as("the fixture really opens a transaction for reads").isTrue();
        assertThat(carrierAskedInTransaction).isFalse();
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    }
}
