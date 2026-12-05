package com.stockflow.order.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.entity.QuoteShippingEstimateJpaEntity;
import com.stockflow.order.internal.repository.QuoteShippingEstimateJpaRepository;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Sales shipping estimate of a quote (HOP-DONG-API-2 SE): the instant figures of the lines from each SKU's carton
 * in the catalogue, the lines left out with their reason, the fingerprint a snapshot is matched by, and a snapshot that
 * copies only the vehicles asked for on exactly the lines sent.
 */
class QuoteShippingEstimateServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-30T03:00:00Z");

    private final QuoteShippingEstimateJpaRepository repository = mock(QuoteShippingEstimateJpaRepository.class);
    private final UomConversionService units = mock(UomConversionService.class);
    private final CustomerSkus customerSkus = mock(CustomerSkus.class);
    private final QuoteShippingEstimator estimator = mock(QuoteShippingEstimator.class);
    private final IdentityService identities = mock(IdentityService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final CustomerOwnership ownership = mock(CustomerOwnership.class);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final QuoteShippingEstimateService service = new QuoteShippingEstimateService(repository, units,
            customerSkus, estimator, identities, ownership, json, Clock.fixed(NOW, ZoneOffset.UTC), transactions);
    private final UUID customerId = UUID.randomUUID();

    private final UUID salesId = UUID.randomUUID();
    private final CurrentUser sales = new CurrentUser(salesId, "sales", Set.of(Role.SALES_STAFF), Set.of(),
            DataScope.ALL, Set.of(), Set.of());
    private final UUID quoteId = UUID.randomUUID();
    /** The cartons the catalogue declares, by SKU. */
    private final Map<String, List<UomConversion>> declared = new HashMap<>();
    private final List<QuoteShippingEstimateJpaEntity> saved = new ArrayList<>();

    @BeforeEach
    void aCatalogue() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        // A cup carton of 50 x 40 x 30 cm, 6.5 kg; a lid carton without a weight; a SKU with only a retired carton.
        declared.put("CUP-A", List.of(carton("50", "40", "30", "6.5", true)));
        declared.put("LID-B", List.of(carton("30", "30", "20", null, true)));
        declared.put("BAG-C", List.of(carton("30", "30", "20", "1", false)));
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
        when(customerSkus.findAll(anyCollection())).thenAnswer(call -> {
            Map<String, CustomerSku> out = new HashMap<>();
            for (Object sku : call.<java.util.Collection<?>>getArgument(0)) {
                if ("NOCARTON-D".equals(sku)) {
                    out.put("NOCARTON-D", mock(CustomerSku.class));
                }
            }
            return out;
        });
        when(identities.displayNames(any())).thenReturn(Map.of(salesId, "Lan Sales"));
        when(repository.headOf(quoteId)).thenReturn(Optional.of(head(3, customerId)));
        when(repository.saveAndFlush(any())).thenAnswer(call -> {
            QuoteShippingEstimateJpaEntity row = call.getArgument(0);
            saved.add(row);
            return row;
        });
        when(estimator.estimate(any())).thenAnswer(call -> List.of(option("TRUCK-5T",
                call.<List<QuoteShippingEstimator.Carton>>getArgument(0).stream()
                        .mapToInt(QuoteShippingEstimator.Carton::count).sum())));
    }

    private static UomConversion carton(String l, String w, String h, String kg, boolean active) {
        return new UomConversion(UUID.randomUUID(), null, "CTN", 50, kg == null ? null : new BigDecimal(kg),
                new BigDecimal(l), new BigDecimal(w), new BigDecimal(h), active, 0);
    }

    /** One option whose vehicle count is the cartons it was asked about, so a test sees which set it answers. */
    private static QuoteShippingEstimator.VehicleOption option(String code, int cartons) {
        return new QuoteShippingEstimator.VehicleOption(UUID.randomUUID(), code, code, cartons, 50, 0, null, null,
                false, false);
    }

    /** An option of a type not planned in time: nothing placed. */
    private static QuoteShippingEstimator.VehicleOption timedOut(String code, int cartons) {
        return new QuoteShippingEstimator.VehicleOption(UUID.randomUUID(), code, code, 0, 0, cartons, null, null,
                true, true);
    }

    private static QuoteShippingEstimateJpaRepository.QuoteHead head(int revision, UUID customer) {
        return new QuoteShippingEstimateJpaRepository.QuoteHead() {
            @Override
            public int getRevision() {
                return revision;
            }

            @Override
            public UUID getCustomerId() {
                return customer;
            }

            @Override
            public String getQuoteNumber() {
                return "QT-20261130-0001";
            }
        };
    }

    private static BusinessException refusal(Runnable call) {
        return catchThrowableOfType(BusinessException.class, call::run);
    }

    @Test
    @DisplayName("SE1: cartons, m³ (3 decimals) and kg (1 decimal) of the lines with a measured carton, each line's "
            + "own figures beside")
    void totals() {
        var totals = service.totals(List.of(new QuoteShippingEstimateService.Line("cup-a", 3),
                new QuoteShippingEstimateService.Line("CUP-A", 1)));

        // 0.5 x 0.4 x 0.3 = 0.06 m³ a carton; 6.5 kg.
        assertThat(totals.cartons()).isEqualTo(4);
        assertThat(totals.volumeM3()).isEqualByComparingTo("0.240").hasScaleOf(3);
        assertThat(totals.weightKg()).isEqualByComparingTo("26.0").hasScaleOf(1);
        assertThat(totals.lines()).extracting(QuoteShippingEstimateService.LineTotal::sku)
                .as("the SKU as the catalogue keeps it").containsExactly("CUP-A", "CUP-A");
        assertThat(totals.lines().get(0).volumeM3()).isEqualByComparingTo("0.180");
        assertThat(totals.lines().get(0).weightKg()).isEqualByComparingTo("19.5");
        assertThat(totals.missing()).isEmpty();
    }

    @Test
    @DisplayName("SE1: a line that cannot be measured is left out with its reason - UNKNOWN_SKU, NO_CARTON (none, "
            + "or only a retired one), NO_CARTON_SIZE - and the rest is still worked out")
    void missingReasons() {
        var totals = service.totals(List.of(new QuoteShippingEstimateService.Line("CUP-A", 2),
                new QuoteShippingEstimateService.Line("LID-B", 5),
                new QuoteShippingEstimateService.Line("BAG-C", 1),
                new QuoteShippingEstimateService.Line("NOCARTON-D", 1),
                new QuoteShippingEstimateService.Line("GHOST-E", 7)));

        assertThat(totals.cartons()).isEqualTo(2);
        assertThat(totals.missing()).containsExactly(
                new QuoteShippingEstimateService.Missing("LID-B",
                        QuoteShippingEstimateService.MissingReason.NO_CARTON_SIZE),
                new QuoteShippingEstimateService.Missing("BAG-C", QuoteShippingEstimateService.MissingReason.NO_CARTON),
                new QuoteShippingEstimateService.Missing("NOCARTON-D",
                        QuoteShippingEstimateService.MissingReason.NO_CARTON),
                new QuoteShippingEstimateService.Missing("GHOST-E",
                        QuoteShippingEstimateService.MissingReason.UNKNOWN_SKU));
        assertThat(totals.lines()).extracting(QuoteShippingEstimateService.LineTotal::estimable)
                .containsExactly(true, false, false, false, false);
        verify(units, times(1)).conversionsOf(any());
        verify(customerSkus, times(1)).findAll(anyCollection());
    }

    @Test
    @DisplayName("the fingerprint: lowercase hex SHA-256 of the batches and the lines sorted by SKU as sku|cartons; "
            + "the order the lines were typed in does not matter, a carton or a batch more does")
    void fingerprint() {
        var a = new QuoteShippingEstimateService.Line("CUP-A", 3);
        var b = new QuoteShippingEstimateService.Line("BAG-C", 2);
        String fingerprint = QuoteShippingEstimateService.fingerprint(2, List.of(a, b));

        assertThat(fingerprint).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(fingerprint).isEqualTo(sha256("2\nBAG-C|2\nCUP-A|3"));
        assertThat(QuoteShippingEstimateService.fingerprint(2, List.of(b, a))).isEqualTo(fingerprint);
        assertThat(QuoteShippingEstimateService.fingerprint(1, List.of(a, b))).isNotEqualTo(fingerprint);
        assertThat(QuoteShippingEstimateService.fingerprint(2, List.of(new QuoteShippingEstimateService.Line("CUP-A",
                4), b))).isNotEqualTo(fingerprint);
    }

    private static String sha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("SE2 with a quote: the whole quote and one even batch (cartons over the batches, rounded up) are "
            + "estimated, and stored as the quote's ON_DEMAND estimate of its current revision")
    void vehiclesOfAQuote() {
        var vehicles = service.vehicles(sales, quoteId, 3, List.of(new QuoteShippingEstimateService.Line("CUP-A", 10),
                new QuoteShippingEstimateService.Line("GHOST-E", 1)));

        assertThat(vehicles.whole()).singleElement().satisfies(o -> assertThat(o.vehicles()).isEqualTo(10));
        assertThat(vehicles.perBatch()).singleElement().satisfies(o -> assertThat(o.vehicles()).as("ceil(10 / 3)")
                .isEqualTo(4));
        assertThat(vehicles.perBatchTotals().cartons()).isEqualTo(4);
        assertThat(vehicles.perBatchTotals().volumeM3()).isEqualByComparingTo("0.240");
        assertThat(vehicles.totals().missing()).hasSize(1);
        assertThat(vehicles.computedByName()).isEqualTo("Lan Sales");
        assertThat(vehicles.computedAt()).isEqualTo(NOW);

        QuoteShippingEstimateJpaEntity row = saved.getFirst();
        assertThat(vehicles.estimateId()).isEqualTo(row.getId());
        assertThat(row.getKind()).isEqualTo("ON_DEMAND");
        assertThat(row.getRevision()).isEqualTo(3);
        assertThat(row.getPlannedDeliveryBatches()).isEqualTo(3);
        assertThat(row.getLinesFingerprint()).isEqualTo(QuoteShippingEstimateService.fingerprint(3,
                List.of(new QuoteShippingEstimateService.Line("CUP-A", 10),
                        new QuoteShippingEstimateService.Line("GHOST-E", 1))));
        assertThat(row.getWholeVehicles()).hasSize(1);
        assertThat(row.getPerBatchVehicles().path("options")).hasSize(1);
        assertThat(row.getComputedBy()).isEqualTo(salesId);
    }

    @Test
    @DisplayName("SE2 without a quote (one being drawn up): estimated, nothing stored; one batch has no even batch")
    void vehiclesOfADraft() {
        var vehicles = service.vehicles(sales, null, null, List.of(new QuoteShippingEstimateService.Line("CUP-A", 2)));

        assertThat(vehicles.estimateId()).isNull();
        assertThat(vehicles.plannedDeliveryBatches()).isEqualTo(1);
        assertThat(vehicles.perBatch()).isNull();
        assertThat(vehicles.perBatchTotals()).isNull();
        verify(estimator, times(1)).estimate(any());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("SE2 refusals: an unknown quote 404, nothing measurable 422, above 3000 cartons 422 - before any "
            + "planning")
    void vehiclesRefusals() {
        UUID unknown = UUID.randomUUID();
        when(repository.headOf(unknown)).thenReturn(Optional.empty());
        assertThat(refusal(() -> service.vehicles(sales, unknown, 1,
                List.of(new QuoteShippingEstimateService.Line("CUP-A", 1)))).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(refusal(() -> service.vehicles(sales, null, 1,
                List.of(new QuoteShippingEstimateService.Line("LID-B", 1)))).errorCode())
                .isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NOTHING_ESTIMABLE);
        assertThat(refusal(() -> service.vehicles(sales, null, 1,
                List.of(new QuoteShippingEstimateService.Line("CUP-A", 2000),
                        new QuoteShippingEstimateService.Line("CUP-A", 1001)))).errorCode())
                .isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS);
        verify(estimator, never()).estimate(any());
    }

    @Test
    @DisplayName("SE2: two lines of 1,500,000,000 cartons - an int sum wraps to a negative under the cap - are refused "
            + "422 TOO_MANY_CARTONS on their long sum, before any planning (BE-2 review S2-1)")
    void cartonsThatWouldWrapAnIntAreRefused() {
        BusinessException refused = refusal(() -> service.vehicles(sales, null, 1,
                List.of(new QuoteShippingEstimateService.Line("CUP-A", 1_500_000_000),
                        new QuoteShippingEstimateService.Line("CUP-A", 1_500_000_000))));

        assertThat(refused.errorCode()).isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_TOO_MANY_CARTONS);
        assertThat(service.totals(List.of(new QuoteShippingEstimateService.Line("CUP-A", 1_500_000_000),
                new QuoteShippingEstimateService.Line("CUP-A", 1_500_000_000))).cartons())
                .as("SE1 counts them without wrapping").isEqualTo(3_000_000_000L);
        verify(estimator, never()).estimate(any());
    }

    @Test
    @DisplayName("SE2 and SE3 on a quote ask whether the caller may act for its customer (14 BR-25): another "
            + "salesperson's customer is refused 409 before anything is planned, stored or read")
    void aQuoteOfAnotherSalespersonsCustomerIsRefused() {
        org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.CUSTOMER_OWNED_BY_OTHER_SALES))
                .when(ownership).requireMayActFor(sales, customerId);

        assertThat(refusal(() -> service.vehicles(sales, quoteId, 1,
                List.of(new QuoteShippingEstimateService.Line("CUP-A", 1)))).errorCode())
                .isEqualTo(ErrorCode.CUSTOMER_OWNED_BY_OTHER_SALES);
        assertThat(refusal(() -> service.estimates(sales, quoteId)).errorCode())
                .isEqualTo(ErrorCode.CUSTOMER_OWNED_BY_OTHER_SALES);
        verify(estimator, never()).estimate(any());
        verify(repository, never()).saveAndFlush(any());
        verify(repository, never()).findFirstByQuoteIdAndKindOrderByComputedAtDescIdDesc(any(), any());
    }

    @Test
    @DisplayName("SE2 without a quote stores nothing and asks no owner")
    void aDraftAsksNoOwner() {
        service.vehicles(sales, null, 1, List.of(new QuoteShippingEstimateService.Line("CUP-A", 1)));
        verify(ownership, never()).requireMayActFor(any(), any());
    }

    @Test
    @DisplayName("SE2: an answer whose every option of a set timed out is returned marked cutOff and is not stored as "
            + "the quote's estimate; one usable option in each set is stored as before (BE-2 review m1)")
    void aCutOffAnswerIsNotStored() {
        org.mockito.Mockito.doReturn(List.of(timedOut("TRUCK-5T", 10), timedOut("TRUCK-8T", 10))).when(estimator)
                .estimate(any());
        var cut = service.vehicles(sales, quoteId, 1, List.of(new QuoteShippingEstimateService.Line("CUP-A", 10)));
        assertThat(cut.cutOff()).isTrue();
        assertThat(cut.estimateId()).isNull();
        assertThat(cut.whole()).hasSize(2);
        verify(repository, never()).saveAndFlush(any());

        // Two batches: the whole quote planned, the even batch cut off in every option - still nothing to keep.
        org.mockito.Mockito.doAnswer(call -> call.<List<QuoteShippingEstimator.Carton>>getArgument(0)
                .getFirst().count() == 10 ? List.of(option("TRUCK-5T", 10)) : List.of(timedOut("TRUCK-5T", 5)))
                .when(estimator).estimate(any());
        var halfCut = service.vehicles(sales, quoteId, 2,
                List.of(new QuoteShippingEstimateService.Line("CUP-A", 10)));
        assertThat(halfCut.cutOff()).isTrue();
        verify(repository, never()).saveAndFlush(any());

        org.mockito.Mockito.doReturn(List.of(option("TRUCK-5T", 10), timedOut("TRUCK-8T", 10))).when(estimator)
                .estimate(any());
        var kept = service.vehicles(sales, quoteId, 1, List.of(new QuoteShippingEstimateService.Line("CUP-A", 10)));
        assertThat(kept.cutOff()).isFalse();
        assertThat(kept.estimateId()).isEqualTo(saved.getFirst().getId());
    }

    @Test
    @DisplayName("SE2: no vehicle type in use is fulfillment's 409, passed on as it is")
    void noVehicleType() {
        org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE))
                .when(estimator).estimate(any());
        assertThat(refusal(() -> service.vehicles(sales, null, 2,
                List.of(new QuoteShippingEstimateService.Line("CUP-A", 4)))).errorCode())
                .isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_NO_VEHICLE_TYPE);
    }

    private static final UUID POLICY = UUID.randomUUID();

    /**
     * A DISTANCE row as the fee estimate writes it: one line of CUP-A, priced by road at 1,100,000 under policy
     * version 1, so the line's suggestion is 110,000 a carton.
     */
    private QuoteShippingEstimateJpaEntity distanceRow(String fingerprint) {
        var lines = List.of(new QuoteShippingEstimateService.LineBudget("CUP-A", 10, List.of(5, 5),
                new BigDecimal("0.06"), new BigDecimal("0.6"), true, null, new BigDecimal("110000")));
        return new QuoteShippingEstimateJpaEntity(UUID.randomUUID(), quoteId, 3, "ON_DEMAND", fingerprint, 2, 10,
                new BigDecimal("0.600"), new BigDecimal("65.0"), json.valueToTree(List.of()), null, null, salesId, NOW)
                .distance(WAREHOUSE, "79", json.valueToTree(lines), null, null)
                .freight(POLICY, 1, "ROAD", new BigDecimal("12.5"), "B", json.valueToTree(List.of()),
                        new BigDecimal("1100000"));
    }

    private static final UUID WAREHOUSE = UUID.randomUUID();
    private static final UUID ADDRESS = UUID.randomUUID();

    private QuoteShippingSnapshots.SentFreight freight(int surcharge) {
        return new QuoteShippingSnapshots.SentFreight(WAREHOUSE, ADDRESS.toString(), List.of(
                new QuoteShippingSnapshots.SentLine("CUP-A", 10, List.of(5, 5), BigDecimal.valueOf(surcharge))),
                BigDecimal.valueOf(surcharge * 10L));
    }

    @Test
    @DisplayName("at send (VC-14, HOP-DONG-API 1.8): the SENT row copies the newest DISTANCE estimate of the quote made "
            + "for exactly the offer - warehouse, address, batches, cartons per batch - whatever its revision, with its "
            + "fee by distance, the fee and the surcharges sent")
    void snapshotCopiesTheMatchingEstimate() {
        String fingerprint = QuoteShippingEstimateService.budgetFingerprint(WAREHOUSE, ADDRESS.toString(), 2,
                freight(120000).lines());
        QuoteShippingEstimateJpaEntity asked = distanceRow(fingerprint);
        when(repository.findFirstByQuoteIdAndKindAndMethodInAndLinesFingerprintOrderByComputedAtDescIdDesc(quoteId,
                "ON_DEMAND", List.of("DISTANCE", "BUDGET"), fingerprint)).thenReturn(Optional.of(asked));
        UUID sender = UUID.randomUUID();
        Instant sentAt = NOW.plusSeconds(60);

        // Revision 4: reopened for a new validity, its shipping as it was.
        service.recordAtSend(quoteId, 4, 2, freight(120000).lines(), sender, sentAt, freight(120000));

        QuoteShippingEstimateJpaEntity sent = saved.getLast();
        assertThat(sent.getKind()).isEqualTo("SENT");
        assertThat(sent.getMethod()).isEqualTo("DISTANCE");
        assertThat(sent.getRevision()).isEqualTo(4);
        assertThat(sent.getLinesFingerprint()).isEqualTo(fingerprint);
        assertThat(sent.getFreightPolicyId()).isEqualTo(POLICY);
        assertThat(sent.getFreightStatus()).isEqualTo("ROAD");
        assertThat(sent.getFreightFee()).isEqualByComparingTo("1100000");
        assertThat(sent.getLineBudgets()).isEqualTo(asked.getLineBudgets());
        assertThat(sent.getShippingFee()).isEqualByComparingTo("1200000");
        assertThat(sent.getSurcharges().get(0).path("lineFee").decimalValue()).isEqualByComparingTo("1200000");
        assertThat(sent.getWholeVehicles()).isNull();
        assertThat(sent.getComputedBy()).isEqualTo(sender);
        assertThat(sent.getComputedAt()).isEqualTo(sentAt);
    }

    @Test
    @DisplayName("review of PR #647: a vehicle budget estimate made before 2026-12-05 for exactly the offer still "
            + "matches - a quote then waiting for its price approval goes out - and its SENT copy is a DISTANCE row with "
            + "its lines as read (no budget per carton) and, estimated before the fee by distance, no fee by distance")
    void aLegacyBudgetEstimateStillMatches() {
        String fingerprint = QuoteShippingEstimateService.budgetFingerprint(WAREHOUSE, ADDRESS.toString(), 2,
                freight(120000).lines());
        QuoteShippingEstimateJpaEntity legacy = new QuoteShippingEstimateJpaEntity(UUID.randomUUID(), quoteId, 3,
                "ON_DEMAND", fingerprint, 2, 10, new BigDecimal("0.600"), new BigDecimal("65.0"),
                json.valueToTree(List.of()), null, null, salesId, NOW);
        // As the vehicle budget wrote it: no longer writable through the entity, so set as the table holds it.
        org.springframework.test.util.ReflectionTestUtils.setField(legacy, "method", "BUDGET");
        org.springframework.test.util.ReflectionTestUtils.setField(legacy, "originWarehouseId", WAREHOUSE);
        org.springframework.test.util.ReflectionTestUtils.setField(legacy, "deliveryProvinceCode", "79");
        org.springframework.test.util.ReflectionTestUtils.setField(legacy, "lineBudgets", json.valueToTree(List.of(
                Map.of("sku", "CUP-A", "cartons", 10, "batchCartons", List.of(5, 5), "cartonVolumeM3", 0.06,
                        "volumeM3", 0.6, "estimable", true, "budgetShare", 1100000, "budgetPerCarton", 110000,
                        "budgetSurchargePerCarton", 110000))));
        when(repository.findFirstByQuoteIdAndKindAndMethodInAndLinesFingerprintOrderByComputedAtDescIdDesc(quoteId,
                "ON_DEMAND", List.of("DISTANCE", "BUDGET"), fingerprint)).thenReturn(Optional.of(legacy));

        service.requireEstimateMatches(quoteId, "QT-1", 2, freight(120000));
        service.recordAtSend(quoteId, 3, 2, freight(120000).lines(), salesId, NOW, freight(120000));

        QuoteShippingEstimateJpaEntity sent = saved.getLast();
        assertThat(sent.getMethod()).isEqualTo("DISTANCE");
        assertThat(sent.getKind()).isEqualTo("SENT");
        assertThat(sent.getLinesFingerprint()).isEqualTo(fingerprint);
        assertThat(sent.getShippingFee()).isEqualByComparingTo("1200000");
        assertThat(sent.getFreightStatus()).isNull();
        assertThat(sent.getLineBudgets().get(0).path("sku").asText()).isEqualTo("CUP-A");
        assertThat(sent.getLineBudgets().get(0).has("budgetPerCarton")).as("no vehicle budget copied").isFalse();
    }

    @Test
    @DisplayName("at send: no fee estimated for exactly the offer (never asked, or a batch, the address or the "
            + "warehouse changed since) refuses the send with QUOTE_SHIPPING_ESTIMATE_STALE and writes nothing")
    void noMatchingEstimateIsStale() {
        when(repository.findFirstByQuoteIdAndKindAndMethodInAndLinesFingerprintOrderByComputedAtDescIdDesc(any(),
                anyString(), any(), anyString())).thenReturn(Optional.empty());

        BusinessException refused = refusal(() -> service.recordAtSend(quoteId, 3, 2, freight(0).lines(), salesId,
                NOW, freight(0)));

        assertThat(refused.errorCode()).isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE);
        assertThat(refusal(() -> service.requireEstimateMatches(quoteId, "QT-1", 2, freight(0))).errorCode())
                .isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE);
        assertThat(saved).isEmpty();
        verify(estimator, never()).estimate(any());
    }

    @Test
    @DisplayName("fingerprint v3: the warehouse, the address route (or province), the batches and each line's split all "
            + "count; the order of the lines and the surcharges do not; a row stored under v2 never matches")
    void theBudgetFingerprint() throws Exception {
        var a = new QuoteShippingSnapshots.SentLine("CUP-A", 10, List.of(5, 5), BigDecimal.ONE);
        var b = new QuoteShippingSnapshots.SentLine("LID-B", 4, List.of(4, 0), null);
        String base = QuoteShippingEstimateService.budgetFingerprint(WAREHOUSE, "a", 2, List.of(a, b));
        assertThat(base).hasSize(64).isEqualTo(QuoteShippingEstimateService.budgetFingerprint(WAREHOUSE, "a", 2,
                List.of(b, new QuoteShippingSnapshots.SentLine("CUP-A", 10, List.of(5, 5), BigDecimal.TEN))));
        assertThat(QuoteShippingEstimateService.budgetFingerprint(UUID.randomUUID(), "a", 2, List.of(a, b)))
                .isNotEqualTo(base);
        assertThat(QuoteShippingEstimateService.budgetFingerprint(WAREHOUSE, "b", 2, List.of(a, b))).isNotEqualTo(base);
        assertThat(QuoteShippingEstimateService.budgetFingerprint(WAREHOUSE, "a", 2, List.of(a,
                new QuoteShippingSnapshots.SentLine("LID-B", 4, List.of(3, 1), null)))).isNotEqualTo(base);
        assertThat(QuoteShippingEstimateService.addressKey(null, "79")).isEqualTo("province:79");
        // Review fix 2026-12-01: a v2 row (the book entry's id) stays readable but is never the offer's fingerprint.
        String v2 = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(
                ("v2\n" + WAREHOUSE + "\na\n2\nCUP-A|10|5,5\nLID-B|4|4,0")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String v3 = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(
                ("v3\n" + WAREHOUSE + "\na\n2\nCUP-A|10|5,5\nLID-B|4|4,0")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(base).isEqualTo(v3).isNotEqualTo(v2);
    }

    @Test
    @DisplayName("SE3: the latest on-demand estimate and the sent snapshots newest first, named in one read; an "
            + "unknown quote is 404")
    void estimates() {
        service.vehicles(sales, quoteId, 2, List.of(new QuoteShippingEstimateService.Line("CUP-A", 10)));
        QuoteShippingEstimateJpaEntity asked = saved.getFirst();
        // A snapshot of a revision sent before the budget: its figures, no vehicles matched.
        QuoteShippingEstimateJpaEntity sent = new QuoteShippingEstimateJpaEntity(UUID.randomUUID(), quoteId, 3, "SENT",
                asked.getLinesFingerprint(), 1, 10, new BigDecimal("0.600"), new BigDecimal("65.0"),
                json.valueToTree(List.of()), null, null, salesId, NOW);
        when(repository.findFirstByQuoteIdAndKindAndMethodOrderByComputedAtDescIdDesc(quoteId, "ON_DEMAND",
                "VEHICLES")).thenReturn(Optional.of(asked));
        QuoteShippingEstimateJpaEntity budget = distanceRow("f".repeat(64));
        when(repository.findFirstByQuoteIdAndKindAndMethodInOrderByComputedAtDescIdDesc(quoteId, "ON_DEMAND",
                List.of("DISTANCE", "BUDGET"))).thenReturn(Optional.of(budget));
        when(repository.findAllByQuoteIdAndKindOrderByComputedAtDescIdDesc(quoteId, "SENT")).thenReturn(List.of(sent));

        var found = service.estimates(sales, quoteId);

        assertThat(found.latestOnDemand().estimateId()).isEqualTo(asked.getId());
        assertThat(found.latestOnDemand().whole()).hasSize(1);
        assertThat(found.latestOnDemand().perBatch()).hasSize(1);
        assertThat(found.latestOnDemand().perBatchTotals().cartons()).isEqualTo(5);
        assertThat(found.latestOnDemand().totals().cartons()).isEqualTo(10);
        assertThat(found.sent()).singleElement().satisfies(s -> {
            assertThat(s.revision()).isEqualTo(3);
            assertThat(s.method()).isEqualTo("VEHICLES");
            assertThat(s.whole()).isNull();
            assertThat(s.sentByName()).isEqualTo("Lan Sales");
        });
        // Q4: the newest fee estimate, its lines and its suggestion read back from the row.
        assertThat(found.latestBudget().estimateId()).isEqualTo(budget.getId());
        assertThat(found.latestBudget().distanceFreight().fee()).isEqualByComparingTo("1100000");
        // Pricing round 2 item 4: the suggested fee is the distance fee shared out by volume, rounded up per carton.
        assertThat(found.latestBudget().suggestedFee()).isEqualByComparingTo("1100000");
        assertThat(found.latestBudget().lines()).singleElement()
                .satisfies(l -> assertThat(l.suggestedSurchargePerCarton()).isEqualByComparingTo("110000"));

        UUID unknown = UUID.randomUUID();
        when(repository.headOf(unknown)).thenReturn(Optional.empty());
        assertThat(refusal(() -> service.estimates(sales, unknown)).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        verify(ownership, times(2)).requireMayActFor(sales, customerId);
    }
}
