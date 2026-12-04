package com.stockflow.order.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerAddressSummary;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.common.domain.GeoPoint;
import com.stockflow.order.api.FreightBudgetSettings;
import com.stockflow.order.internal.domain.QuoteDeliveryAddress;
import com.stockflow.order.internal.entity.QuoteShippingEstimateJpaEntity;
import com.stockflow.order.internal.repository.QuoteShippingEstimateJpaRepository;
import com.stockflow.order.spi.QuoteFreightPricing;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Q3, the shipping budget of an offer (HOP-DONG-API §1.3 - §1.5, §3.3): batches split and checked, identical batches
 * priced once, the budget and the suggestion by volume, NOT_PRICED answered and stored, nothing held while pricing.
 */
class QuoteShippingBudgetServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");
    private static final UUID WAREHOUSE = UUID.randomUUID();

    private final QuoteShippingEstimateJpaRepository repository = mock(QuoteShippingEstimateJpaRepository.class);
    private final UomConversionService units = mock(UomConversionService.class);
    private final CustomerSkus customerSkus = mock(CustomerSkus.class);
    private final IdentityService identities = mock(IdentityService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final CustomerOwnership ownership = mock(CustomerOwnership.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final FreightBudgetSettings settings = mock(FreightBudgetSettings.class);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final QuoteShippingEstimateService estimates = new QuoteShippingEstimateService(repository, units,
            customerSkus, mock(QuoteShippingEstimator.class), identities, ownership, json,
            Clock.fixed(NOW, ZoneOffset.UTC), transactions);

    private final UUID customerId = UUID.randomUUID();
    private final UUID quoteId = UUID.randomUUID();
    private final UUID addressId = UUID.randomUUID();
    private final CurrentUser sales = new CurrentUser(UUID.randomUUID(), "sales", Set.of(Role.SALES_STAFF), Set.of(),
            DataScope.ALL, Set.of(), Set.of());
    private final List<QuoteShippingEstimateJpaEntity> saved = new ArrayList<>();
    /** The batches the pricing was asked for, and whether a transaction was open while it ran. */
    private final List<List<QuoteFreightPricing.Batch>> asked = new ArrayList<>();
    private final AtomicBoolean transactionWhilePricing = new AtomicBoolean();
    /** The routes the pricing was asked for. */
    private final List<QuoteFreightPricing.Route> routes = new ArrayList<>();
    private QuoteFreightPricing.NotPriced notPriced;

    /** Every batch priced at one 5-tonne truck at 1 500 000 excl. VAT (VC-4, the worked example of §1.13). */
    private final QuoteFreightPricing pricing = (route, batches) -> {
        transactionWhilePricing.set(TransactionSynchronizationManager.isActualTransactionActive());
        asked.add(batches);
        routes.add(route);
        List<QuoteFreightPricing.BatchPrice> prices = new ArrayList<>();
        for (QuoteFreightPricing.Batch batch : batches) {
            prices.add(notPriced != null ? new QuoteFreightPricing.BatchPrice(batch.batchNo(), List.of(), null, null,
                    null, null, null, null, null, null, null, null, null, notPriced)
                    : new QuoteFreightPricing.BatchPrice(batch.batchNo(), List.of(), new QuoteFreightPricing.Chosen(
                    UUID.randomUUID(), "TRUCK_5T", "5 tan", 1, 70), QuoteFreightPricing.PriceSource.AHAMOVE_ESTIMATE,
                    null, "AHAMOVE", "PRODUCTION", null, "SGN-5T", new BigDecimal("1620000"),
                    new BigDecimal("120000"), new BigDecimal("1500000.0000"), new BigDecimal("1500000.0000"), null));
        }
        return new QuoteFreightPricing.Answer(route.dropOff() == null ? "PROVINCE_ONLY" : "INTRA_PROVINCE", "79",
                NOW, prices);
    };

    private final QuoteShippingBudgetService service = new QuoteShippingBudgetService(estimates, pricing, settings,
            customers, warehouses, ownership, Clock.fixed(NOW, ZoneOffset.UTC));

    @BeforeEach
    void aCatalogue() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        Map<String, List<UomConversion>> declared = new HashMap<>();
        declared.put("A", List.of(carton("50", "40", "40")));
        declared.put("B", List.of(carton("60", "40", "50")));
        when(units.conversionsOf(any())).thenAnswer(call -> {
            Map<String, List<UomConversion>> out = new HashMap<>();
            for (Object sku : call.<java.util.Collection<?>>getArgument(0)) {
                String code = ((com.stockflow.common.domain.Sku) sku).code();
                if (declared.containsKey(code)) {
                    out.put(code, declared.get(code));
                }
            }
            return out;
        });
        when(customerSkus.findAll(anyCollection())).thenReturn(Map.of());
        when(identities.displayNames(any())).thenReturn(Map.of(sales.userId(), "Lan Sales"));
        when(repository.headOf(quoteId)).thenReturn(Optional.of(new QuoteShippingEstimateJpaRepository.QuoteHead() {
            @Override public int getRevision() { return 2; }
            @Override public UUID getCustomerId() { return customerId; }
            @Override public String getQuoteNumber() { return "QT-1"; }
        }));
        when(repository.saveAndFlush(any())).thenAnswer(call -> {
            saved.add(call.getArgument(0));
            return call.getArgument(0);
        });
        when(settings.current()).thenReturn(new FreightBudgetSettings.Current(new BigDecimal("10.00"), 0));
        when(warehouses.findWarehouse(WAREHOUSE)).thenReturn(Optional.of(new WarehouseView(WAREHOUSE, "HCM", "Kho HCM",
                "1 Kho", true)));
        when(customers.listAddresses(customerId, null, true)).thenReturn(List.of(new CustomerAddressSummary(addressId,
                customerId, "SHIPPING", "Nguyen Van A", "0901234567", "12 Le Loi", null, "26734", "Ben Nghe", "79",
                "Ho Chi Minh", "VN", null, false, 0)));
    }

    private static UomConversion carton(String l, String w, String h) {
        return new UomConversion(UUID.randomUUID(), null, "CTN", 50, new BigDecimal("8"), new BigDecimal(l),
                new BigDecimal(w), new BigDecimal(h), true, 0);
    }

    private QuoteShippingBudgetService.Request request(int batches, QuoteShippingBudgetService.RequestLine... lines) {
        return new QuoteShippingBudgetService.Request(quoteId, null, WAREHOUSE, addressId, null, batches,
                List.of(lines));
    }

    @Test
    @DisplayName("§1.13 through the service: two different batches priced, B = 3 300 000, s_A 7 334, s_B 11 000, "
            + "stored as the quote's BUDGET row with nothing held while pricing")
    void theWorkedExample() {
        QuoteShippingEstimateService.Budget budget = service.estimate(sales, request(2,
                new QuoteShippingBudgetService.RequestLine("A", 300, null),
                new QuoteShippingBudgetService.RequestLine("B", 100, List.of(60, 40))));

        assertThat(asked).singleElement().satisfies(b -> assertThat(b).hasSize(2));
        assertThat(transactionWhilePricing).isFalse();
        assertThat(budget.status()).isEqualTo("PRICED");
        assertThat(budget.routeKind()).isEqualTo("INTRA_PROVINCE");
        assertThat(budget.contingencyPercent()).isEqualByComparingTo("10");
        assertThat(budget.estimatedCost()).isEqualByComparingTo("3000000");
        assertThat(budget.budget()).isEqualByComparingTo("3300000");
        assertThat(budget.lines()).extracting(QuoteShippingEstimateService.LineBudget::budgetSurchargePerCarton)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("7334"), new BigDecimal("11000"));
        // Pricing round 2 item 4: the suggestion is the distance fee shared out; with no distance policy, none.
        assertThat(budget.lines()).extracting(QuoteShippingEstimateService.LineBudget::suggestedSurchargePerCarton)
                .containsOnlyNulls();
        assertThat(budget.lines().getFirst().batchCartons()).as("even split").containsExactly(150, 150);
        assertThat(budget.suggestedFee()).isNull();
        assertThat(budget.batches()).extracting(QuoteShippingEstimateService.BudgetBatch::cartons)
                .containsExactly(210, 190);
        assertThat(budget.batches().getFirst().carrierEnvironment()).isEqualTo("PRODUCTION");
        assertThat(budget.fingerprint()).isEqualTo(QuoteShippingEstimateService.budgetFingerprint(WAREHOUSE,
                "addr:79|26734|12 le loi|||", 2, List.of(new QuoteShippingSnapshots.SentLine("A", 300, List.of(150, 150), null),
                        new QuoteShippingSnapshots.SentLine("B", 100, List.of(60, 40), null))));
        QuoteShippingEstimateJpaEntity row = saved.getFirst();
        assertThat(budget.estimateId()).isEqualTo(row.getId());
        assertThat(row.getMethod()).isEqualTo("BUDGET");
        assertThat(row.getKind()).isEqualTo("ON_DEMAND");
        assertThat(row.getRevision()).isEqualTo(2);
        assertThat(row.getLinesFingerprint()).isEqualTo(budget.fingerprint());
        assertThat(row.getBudget()).isEqualByComparingTo("3300000");
        assertThat(row.getOriginWarehouseId()).isEqualTo(WAREHOUSE);
        verify(ownership).requireMayActFor(sales, customerId);
    }

    @Test
    @DisplayName("identical batches are planned and priced once, each batch costed")
    void identicalBatchesPricedOnce() {
        QuoteShippingEstimateService.Budget budget = service.estimate(sales, request(3,
                new QuoteShippingBudgetService.RequestLine("A", 30, null)));

        assertThat(asked).singleElement().satisfies(b -> assertThat(b).hasSize(1));
        assertThat(budget.batches()).hasSize(3).allSatisfy(b -> {
            assertThat(b.status()).isEqualTo("PRICED");
            assertThat(b.costExclVat()).isEqualByComparingTo("1500000");
        });
        assertThat(budget.estimatedCost()).isEqualByComparingTo("4500000");
    }

    @Test
    @DisplayName("a batch not priced makes the estimate NOT_PRICED with its reason - answered and stored, never refused")
    void notPricedIsStored() {
        notPriced = QuoteFreightPricing.NotPriced.TIMED_OUT;

        QuoteShippingEstimateService.Budget budget = service.estimate(sales, request(1,
                new QuoteShippingBudgetService.RequestLine("A", 30, null)));

        assertThat(budget.status()).isEqualTo("NOT_PRICED");
        assertThat(budget.notPricedReason()).isEqualTo("TIMED_OUT");
        assertThat(budget.budget()).isNull();
        assertThat(budget.lines().getFirst().suggestedSurchargePerCarton()).isNull();
        assertThat(budget.lines().getFirst().budgetSurchargePerCarton()).isNull();
        assertThat(saved.getFirst().getStatus()).isEqualTo("NOT_PRICED");
        assertThat(saved.getFirst().getBudget()).isNull();
    }

    @Test
    @DisplayName("nothing measurable: NOT_PRICED / NOTHING_ESTIMABLE, the line named with its reason; a batch above "
            + "3000 cartons is not planned (TOO_MANY_CARTONS)")
    void nothingEstimableAndTooMany() {
        QuoteShippingEstimateService.Budget none = service.estimate(sales, request(1,
                new QuoteShippingBudgetService.RequestLine("GHOST", 5, null)));
        assertThat(none.notPricedReason()).isEqualTo("NOTHING_ESTIMABLE");
        assertThat(none.lines().getFirst().missingReason()).isEqualTo("UNKNOWN_SKU");

        QuoteShippingEstimateService.Budget many = service.estimate(sales, request(1,
                new QuoteShippingBudgetService.RequestLine("A", 3001, null)));
        assertThat(many.status()).isEqualTo("NOT_PRICED");
        assertThat(many.notPricedReason()).isEqualTo("TOO_MANY_CARTONS");
    }

    @Test
    @DisplayName("review fix 2026-12-01 (§1.4): a batch holding only cartons that cannot be measured is NOT_PRICED / "
            + "NOTHING_ESTIMABLE - its truck is unknown, not free - so the quote has no budget")
    void aBatchOfUnmeasurableCartonsIsNotPriced() {
        QuoteShippingEstimateService.Budget budget = service.estimate(sales, request(2,
                new QuoteShippingBudgetService.RequestLine("A", 10, List.of(10, 0)),
                new QuoteShippingBudgetService.RequestLine("GHOST", 5, List.of(0, 5))));

        assertThat(budget.batches().get(0).status()).isEqualTo("PRICED");
        assertThat(budget.batches().get(1).status()).isEqualTo("NOT_PRICED");
        assertThat(budget.batches().get(1).notPricedReason()).isEqualTo("NOTHING_ESTIMABLE");
        assertThat(budget.batches().get(1).costExclVat()).isNull();
        assertThat(budget.status()).isEqualTo("NOT_PRICED");
        assertThat(budget.notPricedReason()).isEqualTo("NOTHING_ESTIMABLE");
        assertThat(budget.budget()).isNull();
        assertThat(saved.getFirst().getBudget()).isNull();
    }

    @Test
    @DisplayName("review fix 2026-12-01 (§1.5): a line that cannot be measured beside measured ones leaves the "
            + "suggestion of the others standing")
    void anUnmeasurableLineKeepsTheSuggestion() {
        QuoteShippingEstimateService.Budget budget = service.estimate(sales, request(1,
                new QuoteShippingBudgetService.RequestLine("A", 30, null),
                new QuoteShippingBudgetService.RequestLine("GHOST", 5, null)));

        assertThat(budget.status()).isEqualTo("PRICED");
        assertThat(budget.budget()).isEqualByComparingTo("1650000");
        assertThat(budget.lines().get(0).budgetSurchargePerCarton()).as("1 650 000 / 30")
                .isEqualByComparingTo("55000");
        assertThat(budget.lines().get(1).budgetSurchargePerCarton()).isNull();
        // Pricing round 2 item 4: the suggested fee follows the distance fee; no distance policy, no suggestion.
        assertThat(budget.suggestedFee()).isNull();
        assertThat(budget.suggestedDifference()).isNull();
    }

    @Test
    @DisplayName("review fix 2026-12-01 (§1.8): a saved quote is priced from the address snapshot it holds, not from the "
            + "book entry edited in place since (same id, another street); the fingerprint names the snapshot's route")
    void aSavedQuoteIsPricedFromItsSnapshot() {
        when(repository.deliveryOf(quoteId)).thenReturn(Optional.of(delivery("  99  OLD   Street ")));

        QuoteShippingEstimateService.Budget budget = service.estimate(sales, request(1,
                new QuoteShippingBudgetService.RequestLine("A", 30, null)));

        assertThat(routes).singleElement().satisfies(route ->
                assertThat(route.dropOff().addressLine()).startsWith("99  OLD   Street").doesNotContain("Le Loi"));
        assertThat(budget.fingerprint()).isEqualTo(QuoteShippingEstimateService.budgetFingerprint(WAREHOUSE,
                "addr:79|26734|99 old street|||", 1, List.of(new QuoteShippingSnapshots.SentLine("A", 30,
                        List.of(30), null))));

        // Another book entry named is one Sales are about to choose: read from the book.
        routes.clear();
        UUID other = UUID.randomUUID();
        when(customers.listAddresses(customerId, null, true)).thenReturn(List.of(new CustomerAddressSummary(other,
                customerId, "SHIPPING", "Tran B", "0907654321", "5 Hai Ba Trung", null, "26734", "Ben Nghe", "79",
                "Ho Chi Minh", "VN", null, false, 0)));
        service.estimate(sales, new QuoteShippingBudgetService.Request(quoteId, null, WAREHOUSE, other, null, 1,
                List.of(new QuoteShippingBudgetService.RequestLine("A", 30, null))));
        assertThat(routes).singleElement().satisfies(route ->
                assertThat(route.dropOff().addressLine()).startsWith("5 Hai Ba Trung"));
    }

    @Test
    @DisplayName("v3 address key: the route, not the book entry's id - spaces and case do not matter, the street, the "
            + "ward and the point do")
    void theAddressKey() {
        GeoPoint point = new GeoPoint(new BigDecimal("10.7769"), new BigDecimal("106.7009"), GeoPoint.Source.GOONG);
        QuoteDeliveryAddress here = new QuoteDeliveryAddress(addressId, "A", "0901", "12  Le Loi ", "Lau 2", "26734",
                "Ben Nghe", "79", "HCM", "VN", null, point);
        assertThat(QuoteShippingEstimateService.addressKey(here, "79"))
                .isEqualTo("addr:79|26734|12 le loi|lau 2|10.776900|106.700900");
        QuoteDeliveryAddress sameRouteOtherId = new QuoteDeliveryAddress(UUID.randomUUID(), "B", "0902", "12 LE LOI",
                "lau  2", "26734", "Ben Nghe", "79", "HCM", "VN", null, point);
        assertThat(QuoteShippingEstimateService.addressKey(sameRouteOtherId, "79"))
                .isEqualTo(QuoteShippingEstimateService.addressKey(here, "79"));
        QuoteDeliveryAddress moved = new QuoteDeliveryAddress(addressId, "A", "0901", "99 Other Street", "Lau 2",
                "26734", "Ben Nghe", "79", "HCM", "VN", null, point);
        assertThat(QuoteShippingEstimateService.addressKey(moved, "79"))
                .isNotEqualTo(QuoteShippingEstimateService.addressKey(here, "79"));
        QuoteDeliveryAddress unplaced = new QuoteDeliveryAddress(addressId, "A", "0901", "12 Le Loi", "Lau 2",
                "26734", "Ben Nghe", "79", "HCM", "VN", null, null);
        assertThat(QuoteShippingEstimateService.addressKey(unplaced, "79"))
                .isNotEqualTo(QuoteShippingEstimateService.addressKey(here, "79"));
        assertThat(QuoteShippingEstimateService.addressKey(null, "79")).isEqualTo("province:79");
    }

    private QuoteShippingEstimateJpaRepository.QuoteDelivery delivery(String line1) {
        return new QuoteShippingEstimateJpaRepository.QuoteDelivery() {
            @Override public UUID getAddressId() { return addressId; }
            @Override public String getRecipientName() { return "Nguyen Van A"; }
            @Override public String getPhone() { return "0901234567"; }
            @Override public String getLine1() { return line1; }
            @Override public String getLine2() { return null; }
            @Override public String getWardCode() { return "26734"; }
            @Override public String getWardName() { return "Ben Nghe"; }
            @Override public String getProvinceCode() { return "79"; }
            @Override public String getProvinceName() { return "Ho Chi Minh"; }
            @Override public String getCountryCode() { return "VN"; }
            @Override public String getPostalCode() { return null; }
            @Override public BigDecimal getLatitude() { return null; }
            @Override public BigDecimal getLongitude() { return null; }
            @Override public String getGeoSource() { return null; }
        };
    }

    @Test
    @DisplayName("refused: a split that does not add up, no address and no province, an address that is not the "
            + "customer's (404) or not a shipping one")
    void refusals() {
        BusinessException split = catchThrowableOfType(BusinessException.class, () -> service.estimate(sales,
                request(2, new QuoteShippingBudgetService.RequestLine("A", 30, List.of(10, 10)))));
        assertThat(split.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(split.fieldErrors().getFirst().field()).isEqualTo("lines[0].batchCartons");

        BusinessException nowhere = catchThrowableOfType(BusinessException.class, () -> service.estimate(sales,
                new QuoteShippingBudgetService.Request(quoteId, null, WAREHOUSE, null, null, 1,
                        List.of(new QuoteShippingBudgetService.RequestLine("A", 3, null)))));
        assertThat(nowhere.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);

        BusinessException foreign = catchThrowableOfType(BusinessException.class, () -> service.estimate(sales,
                new QuoteShippingBudgetService.Request(quoteId, null, WAREHOUSE, UUID.randomUUID(), null, 1,
                        List.of(new QuoteShippingBudgetService.RequestLine("A", 3, null)))));
        assertThat(foreign.errorCode()).isEqualTo(ErrorCode.ADDRESS_NOT_FOUND);
        assertThat(asked).isEmpty();
        assertThat(saved).isEmpty();
    }

    @Test
    @DisplayName("a draft not saved yet may be priced by province alone; nothing is stored without a quote")
    void byProvinceWithoutAQuote() {
        QuoteShippingEstimateService.Budget budget = service.estimate(sales, new QuoteShippingBudgetService.Request(
                null, null, WAREHOUSE, null, "79", 1, List.of(new QuoteShippingBudgetService.RequestLine("A", 3,
                null))));
        assertThat(budget.routeKind()).isEqualTo("PROVINCE_ONLY");
        assertThat(budget.estimateId()).isNull();
        assertThat(saved).isEmpty();
        assertThat(budget.fingerprint()).isEqualTo(QuoteShippingEstimateService.budgetFingerprint(WAREHOUSE,
                "province:79", 1, List.of(new QuoteShippingSnapshots.SentLine("A", 3, List.of(3), null))));
    }

    // ---- pricing plan 2026-12-03 section 2: the shipping fee by distance band x m3 ------------------------------------

    private final FreightDistancePolicyService policies = mock(FreightDistancePolicyService.class);
    private final FreightDistanceService distances = mock(FreightDistanceService.class);
    private static final com.stockflow.order.internal.domain.FreightDistancePolicy POLICY =
            com.stockflow.order.internal.domain.FreightDistancePolicy.of(List.of(
                    new com.stockflow.order.internal.domain.FreightDistancePolicy.BandSpec("A", new BigDecimal("10"),
                            new BigDecimal("30000"), new BigDecimal("120000"), null),
                    new com.stockflow.order.internal.domain.FreightDistancePolicy.BandSpec("B", new BigDecimal("20"),
                            new BigDecimal("50000"), new BigDecimal("150000"), null),
                    new com.stockflow.order.internal.domain.FreightDistancePolicy.BandSpec("C", null,
                            new BigDecimal("80000"), new BigDecimal("180000"), new BigDecimal("4000"))),
                    new BigDecimal("50000"), new BigDecimal("1000"));
    private final UUID policyId = UUID.randomUUID();

    private void distancePolicy() {
        when(policies.current()).thenReturn(new FreightDistancePolicyService.PolicyView(policyId, 1, POLICY, null, NOW,
                null, null));
        service.distanceFreight(policies, distances);
    }

    @Test
    @DisplayName("section 2: with no point on the address and no band chosen, nothing is priced by distance - "
            + "NO_DESTINATION kept on the row under the version read, Goong never asked")
    void noDestinationNoFee() {
        distancePolicy();
        QuoteShippingEstimateService.Budget budget = service.estimate(sales, request(1,
                new QuoteShippingBudgetService.RequestLine("A", 10, null)));

        assertThat(budget.distanceFreight().status()).isEqualTo("NO_DESTINATION");
        assertThat(budget.distanceFreight().fee()).isNull();
        assertThat(budget.distanceFreight().batches()).isEmpty();
        QuoteShippingEstimateJpaEntity row = saved.getFirst();
        assertThat(row.getFreightPolicyId()).isEqualTo(policyId);
        assertThat(row.getFreightPolicyVersion()).isEqualTo(1);
        assertThat(row.getFreightStatus()).isEqualTo("NO_DESTINATION");
        assertThat(row.getFreightFee()).isNull();
        org.mockito.Mockito.verify(distances, org.mockito.Mockito.never()).roadDistance(any(), any());
    }

    @Test
    @DisplayName("section 2: a band chosen by hand prices every batch by its m3 (A 0.08, B 0.12 m3 a carton), each "
            + "batch rounded up on its own; the fee is shared per carton by volume as a suggestion")
    void bandChosenByHand() {
        distancePolicy();
        QuoteShippingEstimateService.Budget budget = service.estimate(sales, new QuoteShippingBudgetService.Request(
                quoteId, null, WAREHOUSE, addressId, null, 2, List.of(
                new QuoteShippingBudgetService.RequestLine("A", 300, null),
                new QuoteShippingBudgetService.RequestLine("B", 100, List.of(60, 40))), "B"));

        // batch 1: 150 x 0.08 + 60 x 0.12 = 19.2 m3; batch 2: 150 x 0.08 + 40 x 0.12 = 16.8 m3.
        com.stockflow.order.internal.domain.FreightDistancePricing.Estimate expected =
                com.stockflow.order.internal.domain.FreightDistancePricing.price(POLICY,
                        com.stockflow.order.internal.domain.FreightDistancePricing.Distance.chosenBand("B"),
                        List.of(new BigDecimal("19.200"), new BigDecimal("16.800")));
        QuoteShippingEstimateService.DistanceFreight freight = budget.distanceFreight();
        assertThat(freight.status()).isEqualTo("BAND_BY_HAND");
        assertThat(freight.bandChosenByHand()).isTrue();
        assertThat(freight.km()).isNull();
        assertThat(freight.bandCode()).isEqualTo("B");
        assertThat(freight.fee()).isEqualByComparingTo(expected.total());
        // 50 000 + 150 000 x 19.2 = 2 930 000; 50 000 + 150 000 x 16.8 = 2 570 000.
        assertThat(freight.fee()).isEqualByComparingTo("5500000");
        assertThat(freight.batches()).extracting(b -> b.fee().toPlainString()).containsExactly("2930000", "2570000");
        assertThat(freight.suggestedSurchargePerCarton()).containsOnlyKeys("A", "B");
        QuoteShippingEstimateJpaEntity row = saved.getFirst();
        assertThat(row.getFreightStatus()).isEqualTo("BAND_BY_HAND");
        assertThat(row.getFreightBandCode()).isEqualTo("B");
        assertThat(row.getFreightFee()).isEqualByComparingTo("5500000");
        assertThat(row.getFreightBatches().size()).isEqualTo(2);
        org.mockito.Mockito.verify(distances, org.mockito.Mockito.never()).roadDistance(any(), any());
    }

    @Test
    @DisplayName("section 2: a road distance from Goong prices by the band it falls in; the stored figures read back")
    void roadDistance() {
        distancePolicy();
        when(customers.listAddresses(customerId, null, true)).thenReturn(List.of(new CustomerAddressSummary(addressId,
                customerId, "SHIPPING", "Nguyen Van A", "0901234567", "12 Le Loi", null, "26734", "Ben Nghe", "79",
                "Ho Chi Minh", "VN", null, false, 0, new GeoPoint(new BigDecimal("10.77"), new BigDecimal("106.70"),
                GeoPoint.Source.GOONG))));
        when(distances.roadDistance(any(), any())).thenReturn(new FreightDistanceService.Distance(
                FreightDistanceService.Status.ROAD, new BigDecimal("25.0"), 25000));

        QuoteShippingEstimateService.Budget budget = service.estimate(sales, request(1,
                new QuoteShippingBudgetService.RequestLine("A", 10, null)));

        // 10 x 0.08 = 0.8 m3, band C: 80 000 + 180 000 x 0.8 + 4 000 x (25 - 20) = 244 000.
        assertThat(budget.distanceFreight().status()).isEqualTo("ROAD");
        assertThat(budget.distanceFreight().km()).isEqualByComparingTo("25.0");
        assertThat(budget.distanceFreight().bandCode()).isEqualTo("C");
        assertThat(budget.distanceFreight().fee()).isEqualByComparingTo("244000");
        assertThat(budget.distanceFreight().suggestedSurchargePerCarton()).containsEntry("A", new BigDecimal("24400"));
        QuoteShippingEstimateService.DistanceFreight read = estimates.distanceFreight(saved.getFirst(),
                budget.lines());
        assertThat(read.fee()).isEqualByComparingTo("244000");
        assertThat(read.batches()).singleElement().satisfies(b -> assertThat(b.minimumApplied()).isFalse());
        // Pricing round 2 item 4: the line's suggestion is the distance fee's share, and the fee suggested its sum.
        assertThat(budget.lines().getFirst().suggestedSurchargePerCarton()).isEqualByComparingTo("24400");
        assertThat(budget.suggestedFee()).isEqualByComparingTo("244000");
        // BO note: the bands in force come with the estimate, the open one flagged as not choosable by hand.
        assertThat(budget.distanceFreight().bands()).extracting(b -> b.code()).containsExactly("A", "B", "C");
        assertThat(budget.distanceFreight().unmeasuredSkus()).isEmpty();
    }

    private void addressWithGeo() {
        when(customers.listAddresses(customerId, null, true)).thenReturn(List.of(new CustomerAddressSummary(addressId,
                customerId, "SHIPPING", "Nguyen Van A", "0901234567", "12 Le Loi", null, "26734", "Ben Nghe", "79",
                "Ho Chi Minh", "VN", null, false, 0, new GeoPoint(new BigDecimal("10.77"), new BigDecimal("106.70"),
                GeoPoint.Source.GOONG))));
    }

    @Test
    @DisplayName("pricing round 2 item 5: a line whose carton cannot be measured leaves the distance fee INCOMPLETE - "
            + "nothing priced, the SKU named - rather than a fee that leaves its cartons out")
    void anUnmeasuredLineMakesTheDistanceFeeIncomplete() {
        distancePolicy();
        addressWithGeo();
        when(distances.roadDistance(any(), any())).thenReturn(new FreightDistanceService.Distance(
                FreightDistanceService.Status.ROAD, new BigDecimal("25.0"), 25000));

        QuoteShippingEstimateService.Budget budget = service.estimate(sales, request(1,
                new QuoteShippingBudgetService.RequestLine("A", 10, null),
                new QuoteShippingBudgetService.RequestLine("GHOST", 5, null)));

        assertThat(budget.distanceFreight().status()).isEqualTo("INCOMPLETE");
        assertThat(budget.distanceFreight().fee()).isNull();
        assertThat(budget.distanceFreight().unmeasuredSkus()).containsExactly("GHOST");
        assertThat(budget.suggestedFee()).isNull();
        assertThat(saved.getFirst().getFreightStatus()).isEqualTo("INCOMPLETE");
        assertThat(saved.getFirst().getFreightFee()).isNull();
    }

    @Test
    @DisplayName("pricing round 2 items 6 and 9: a band chosen by hand is refused where the road distance is known; "
            + "the origin the estimate was asked from is kept on the row")
    void aBandByHandIsRefusedWhenTheRoadIsKnown() {
        distancePolicy();
        addressWithGeo();
        when(distances.roadDistance(any(), any())).thenReturn(new FreightDistanceService.Distance(
                FreightDistanceService.Status.ROAD, new BigDecimal("25.0"), 25000));

        BusinessException refused = catchThrowableOfType(BusinessException.class, () -> service.estimate(sales,
                new QuoteShippingBudgetService.Request(quoteId, null, WAREHOUSE, addressId, null, 1, List.of(
                        new QuoteShippingBudgetService.RequestLine("A", 10, null)), "A")));
        assertThat(refused).isNotNull();
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(saved).isEmpty();

        when(distances.originKey(WAREHOUSE)).thenReturn("10.753000,106.729000");
        service.estimate(sales, request(1, new QuoteShippingBudgetService.RequestLine("A", 10, null)));
        assertThat(saved.getFirst().getFreightOriginKey()).isEqualTo("10.753000,106.729000");
    }
}
