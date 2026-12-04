package com.stockflow.order.internal.service;

import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The carton measuring the quote estimate and the redelivery fee suggestion share (redelivery spec §3.9.1): each SKU's
 * one carton from the catalogue, a line that cannot be measured kept with its reason, the planner's millimetres and the
 * totals of what can be measured.
 */
class CartonMeasuresTest {

    private final UomConversionService units = mock(UomConversionService.class);
    private final CustomerSkus customerSkus = mock(CustomerSkus.class);
    private final CartonMeasures measures = new CartonMeasures(units, customerSkus);
    private final Map<String, List<UomConversion>> declared = new HashMap<>();

    @BeforeEach
    void aCatalogue() {
        declared.put("CUP-A", List.of(carton("50", "40", "30.04", "6.5", true)));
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
    }

    private static UomConversion carton(String l, String w, String h, String kg, boolean active) {
        return new UomConversion(UUID.randomUUID(), null, "CTN", 50, kg == null ? null : new BigDecimal(kg),
                new BigDecimal(l), new BigDecimal(w), new BigDecimal(h), active, 0);
    }

    @Test
    @DisplayName("each line measured or kept with its reason, in input order; the SKU normalised")
    void measuredOrWhyNot() {
        List<CartonMeasures.Measured> measured = measures.measure(List.of(
                new QuoteShippingEstimateService.Line("cup-a", 3), new QuoteShippingEstimateService.Line("LID-B", 2),
                new QuoteShippingEstimateService.Line("BAG-C", 1),
                new QuoteShippingEstimateService.Line("NOCARTON-D", 1),
                new QuoteShippingEstimateService.Line("GHOST-E", 7), new QuoteShippingEstimateService.Line(" ", 1)));

        assertThat(measured).extracting(CartonMeasures.Measured::sku)
                .containsExactly("CUP-A", "LID-B", "BAG-C", "NOCARTON-D", "GHOST-E", " ");
        assertThat(measured).extracting(CartonMeasures.Measured::missing).containsExactly(null,
                QuoteShippingEstimateService.MissingReason.NO_CARTON_SIZE,
                QuoteShippingEstimateService.MissingReason.NO_CARTON,
                QuoteShippingEstimateService.MissingReason.NO_CARTON,
                QuoteShippingEstimateService.MissingReason.UNKNOWN_SKU,
                QuoteShippingEstimateService.MissingReason.UNKNOWN_SKU);
    }

    @Test
    @DisplayName("the planner's cartons in millimetres, half up; totals of the measured lines only")
    void cartonsAndTotals() {
        List<CartonMeasures.Measured> measured = measures.measure(List.of(
                new QuoteShippingEstimateService.Line("CUP-A", 3), new QuoteShippingEstimateService.Line("LID-B", 2)));
        List<CartonMeasures.Measured> estimable = measured.stream().filter(m -> m.missing() == null).toList();

        assertThat(CartonMeasures.cartons(estimable)).containsExactly(new QuoteShippingEstimator.Carton("CUP-A", 500,
                400, 300, new BigDecimal("6.5"), 3));
        QuoteShippingEstimateService.Totals totals = CartonMeasures.totalsOf(measured);
        assertThat(totals.cartons()).isEqualTo(3);
        assertThat(totals.volumeM3()).isEqualByComparingTo("0.180");
        assertThat(totals.weightKg()).isEqualByComparingTo("19.5");
        assertThat(totals.missing()).extracting(QuoteShippingEstimateService.Missing::sku).containsExactly("LID-B");
    }

    @Test
    @DisplayName("a SKU with a declared carton is not looked up among the customer's SKUs")
    void customerSkusOnlyForTheUndeclared() {
        measures.measure(List.of(new QuoteShippingEstimateService.Line("CUP-A", 1)));
        verify(customerSkus, never()).findAll(anyCollection());
    }
}
