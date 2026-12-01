package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierPickupPointJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierServiceCodeJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierPickupPointJpaRepository;
import com.stockflow.fulfillment.internal.repository.CarrierServiceCodeJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The vehicle budget of a quote's delivery batches (HOP-DONG-API §1.3, VC-5): the rental catalogue chooses the
 * vehicle, the carrier prices it when the route allows (VAT split off), the rental price otherwise, with the reason
 * recorded; one carrier call for the whole estimate, at tomorrow 09:00 in Vietnam, never inside a transaction;
 * identical batches planned once. The planner and the carrier are fakes: what is proved is how the service drives them.
 */
class QuoteFreightPricingServiceTest {

    private static final UUID WAREHOUSE = UUID.randomUUID();
    private static final String HCM = "79";
    private static final String HANOI = "01";
    /** 20:30 UTC on 1 December is 03:30 on 2 December in Vietnam: "tomorrow" there is 3 December. */
    private static final Instant NOW = Instant.parse("2026-12-01T20:30:00Z");
    private static final Instant TOMORROW_9_VN = Instant.parse("2026-12-03T02:00:00Z");

    private final VehicleTypeJpaRepository vehicleTypes = mock(VehicleTypeJpaRepository.class);
    private final CarrierJpaRepository carriers = mock(CarrierJpaRepository.class);
    private final CarrierPickupPointJpaRepository pickupPoints = mock(CarrierPickupPointJpaRepository.class);
    private final CarrierServiceCodeJpaRepository serviceCodes = mock(CarrierServiceCodeJpaRepository.class);
    private final CarrierEstimates estimates = mock(CarrierEstimates.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    private final List<VehicleTypeJpaEntity> catalogue = new ArrayList<>();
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

        when(vehicleTypes.findAllById(any())).thenAnswer(call -> {
            readInTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            Set<UUID> ids = new java.util.HashSet<>();
            StreamSupport.stream(((Iterable<UUID>) call.getArgument(0)).spliterator(), false).forEach(ids::add);
            return catalogue.stream().filter(t -> ids.contains(t.getId())).toList();
        });
        when(carriers.findAll()).thenAnswer(call -> List.copyOf(carrierRows));
        when(pickupPoints.findByWarehouseId(any())).thenAnswer(call -> points.stream()
                .filter(p -> p.getWarehouseId().equals(call.getArgument(0))).toList());
        when(serviceCodes.findByCarrierIdOrderByProvinceCodeAscServiceCodeAsc(any())).thenAnswer(call -> codes.stream()
                .filter(c -> c.getCarrierId().equals(call.getArgument(0))).toList());

        truck5 = type("TRUCK_5T", "1400000");
        truck8 = type("TRUCK_8T", "2000000");
        aha = apiCarrier("AHA");
        points.add(pickup(aha, HCM));
        codes.add(code(aha, truck5, HCM, "SGN-TRUCK-500"));
        codes.add(code(aha, truck8, HCM, "SGN-TRUCK-800"));
        planner = cartons -> List.of(option(truck5, 1));

        QuoteShippingEstimator estimator = cartons -> {
            planned.add(cartons);
            return planner.apply(cartons);
        };
        service = new QuoteFreightPricingService(estimator, carriers, pickupPoints, serviceCodes, vehicleTypes,
                estimates, new AhamoveProperties("https://stg", "https://prod", "cancel", null), transactions,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void noTransactionLeft() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    // ------------------------------------------------------------------------------------------------------ fixtures

    private VehicleTypeJpaEntity type(String code, String rentalPrice) {
        VehicleTypeJpaEntity t = new VehicleTypeJpaEntity(UUID.randomUUID(), code);
        t.apply("Truck " + code, "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("5000"), 10,
                rentalPrice == null ? null : new BigDecimal(rentalPrice), "ACTIVE");
        catalogue.add(t);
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

    // ------------------------------------------------------------------------------------------------------- tests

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
        assertThat(asked.getValue()).containsExactly("SGN-TRUCK-500", "SGN-TRUCK-800");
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
        assertThat(b.unitPriceInclVat()).isNull();
        assertThat(b.unitVat()).isNull();
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1400000");
        assertThat(b.costExclVat()).isEqualByComparingTo("1400000");
        verify(estimates, never()).estimate(any(), any(), any(), any(), any());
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
        assertThat(b.serviceCode()).isEqualTo("SGN-TRUCK-500");
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1400000");
        assertThat(answer.carrierOrderTime()).isEqualTo(TOMORROW_9_VN);
    }

    @Test
    @DisplayName("a carrier that cannot even be called (no key) is no answer, not an error")
    void aCallThatCannotBeMadeIsNoAnswer() {
        when(estimates.estimate(any(), any(), any(), any(), any()))
                .thenThrow(new BusinessException(ErrorCode.CARRIER_NOT_API_BOOKING, "no API settings"));

        BatchPrice b = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.CARRIER_NO_ANSWER);
    }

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
    @DisplayName("a refused code with no rental price falls to the next candidate, which the carrier prices (O-2)")
    void aRefusedCodeWithoutARentalPriceFallsToTheNextCandidate() {
        VehicleTypeJpaEntity van = type("VAN_1T", null);
        VehicleTypeJpaEntity pickupTruck = type("PICKUP_2T", null);
        codes.add(code(aha, van, HCM, "SGN-VAN"));
        codes.add(code(aha, pickupTruck, HCM, "SGN-PICKUP"));
        planner = cartons -> List.of(option(van, 2), option(pickupTruck, 1));
        carrierAnswers(answered(CarrierBookingGateway.ServiceEstimate.refused("SGN-VAN", "OUT_OF_SERVICE", "no"),
                priced("SGN-PICKUP", "1080000", "80000")));

        BatchPrice b = service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.chosen().vehicleTypeId()).isEqualTo(pickupTruck.getId());
        assertThat(b.priceSource()).isEqualTo(PriceSource.AHAMOVE_ESTIMATE);
        assertThat(b.unitPriceExclVat()).isEqualByComparingTo("1000000");
        assertThat(b.costExclVat()).isEqualByComparingTo("1000000");
        assertThat(b.carrierPriceMissing()).isNull();
    }

    @Test
    @DisplayName("no address: priced by province only, NO_ADDRESS, the carrier not asked")
    void noDropOffIsProvinceOnly() {
        Route draft = new Route(WAREHOUSE, HCM, null, "QUOTE-DRAFT");

        Answer answer = service.price(draft, List.of(batch(1, carton("A", 10))));

        assertThat(answer.routeKind()).isEqualTo("PROVINCE_ONLY");
        assertThat(answer.carrierOrderTime()).isNull();
        BatchPrice b = answer.batches().getFirst();
        assertThat(b.priceSource()).isEqualTo(PriceSource.RENTAL_PRICE);
        assertThat(b.carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_ADDRESS);
        assertThat(b.serviceCode()).isNull();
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

        aha.apply("AHA", "Ahamove", null, null, "INACTIVE");
        assertThat(service.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst()
                .carrierPriceMissing()).isEqualTo(CarrierPriceMissing.NO_API_CARRIER);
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

    @Test
    @DisplayName("one carrier call for every batch, asking every mapped code of every candidate")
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
    @DisplayName("the order time is tomorrow 09:00 in Vietnam, whatever the hour in UTC")
    void theOrderTimeIsTomorrowNineInVietnam() {
        assertThat(service.orderTime()).isEqualTo(TOMORROW_9_VN);
        QuoteFreightPricingService lateEvening = new QuoteFreightPricingService(c -> List.of(), carriers,
                pickupPoints, serviceCodes, vehicleTypes, estimates, null, transactions,
                Clock.fixed(Instant.parse("2026-12-01T16:59:00Z"), ZoneOffset.UTC));
        // 23:59 on 1 December in Vietnam: tomorrow is 2 December.
        assertThat(lateEvening.orderTime()).isEqualTo(Instant.parse("2026-12-02T02:00:00Z"));
    }

    @Test
    @DisplayName("more than 3000 cartons in a batch: TOO_MANY_CARTONS, not planned; the other batches still priced")
    void aBatchAboveTheCapIsNotPlanned() {
        Answer answer = service.price(new Route(WAREHOUSE, HCM, null, "QUOTE-DRAFT"),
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
    @DisplayName("every option timed out: TIMED_OUT; complete options with no price at all: NO_PRICED_VEHICLE")
    void notPricedReasons() {
        planner = cartons -> List.of(timedOut(truck5), timedOut(truck8));
        Route draft = new Route(WAREHOUSE, HCM, null, "QUOTE-DRAFT");
        assertThat(service.price(draft, List.of(batch(1, carton("A", 10)))).batches().getFirst().notPriced())
                .isEqualTo(NotPriced.TIMED_OUT);

        planner = cartons -> List.of(incomplete(truck5), timedOut(truck8));
        assertThat(service.price(draft, List.of(batch(1, carton("A", 10)))).batches().getFirst().notPriced())
                .isEqualTo(NotPriced.NO_PRICED_VEHICLE);

        VehicleTypeJpaEntity unpriced = type("VAN_1T", null);
        planner = cartons -> List.of(option(unpriced, 1));
        BatchPrice b = service.price(draft, List.of(batch(1, carton("A", 10)))).batches().getFirst();
        assertThat(b.notPriced()).isEqualTo(NotPriced.NO_PRICED_VEHICLE);
        assertThat(b.options()).hasSize(1);
        assertThat(b.chosen()).isNull();
        assertThat(b.carrierPriceMissing()).isNull();
    }

    @Test
    @DisplayName("no active vehicle type: NO_VEHICLE_TYPE for the batch, not an error")
    void noVehicleType() {
        QuoteFreightPricingService none = new QuoteFreightPricingService(c -> {
            throw new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE, "none");
        }, carriers, pickupPoints, serviceCodes, vehicleTypes, estimates, null, transactions, Clock.systemUTC());

        BatchPrice b = none.price(intraProvince(), List.of(batch(1, carton("A", 10)))).batches().getFirst();

        assertThat(b.notPriced()).isEqualTo(NotPriced.NO_VEHICLE_TYPE);
        verify(estimates, never()).estimate(any(), any(), any(), any(), any());
    }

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
