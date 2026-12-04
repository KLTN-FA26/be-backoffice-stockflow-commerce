package com.stockflow.order.internal.service;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.id.Identifiers;
import com.stockflow.order.api.DeliveredShipment;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderShippingFee;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.api.ShippingFeeWaiver;
import com.stockflow.order.api.ShippingFeeWaivers;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderFee;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.TaxRates;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.TaxClass;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the order tells the e-invoice about a delivered shipment (WF-05 E2): the goods at the order's prices, the VAT
 * rate of the day of delivery by the product's tax class, the order's fees whole, and where the shipment stands among
 * the order's deliveries. The order is a real aggregate brought to its deliveries the way the application brings it.
 */
class DeliveredShipmentsServiceTest {

    private static final Instant PLACED = Instant.parse("2026-11-02T03:00:00Z");
    private static final Instant FIRST_DELIVERY = Instant.parse("2026-11-10T03:00:00Z");
    /** 2026-11-12 in Vietnam, though still the 11th in UTC: the invoice's day is Vietnam's. */
    private static final Instant SECOND_DELIVERY = Instant.parse("2026-11-11T18:30:00Z");
    private static final UUID HCM = UUID.randomUUID();
    private static final UUID STAFF = UUID.randomUUID();
    private static final UUID S1 = UUID.randomUUID();
    private static final UUID S2 = UUID.randomUUID();
    private static final BigDecimal TEN = new BigDecimal("10");

    private final OrderRepository orders = mock(OrderRepository.class);
    private final SalesContractRepository contracts = mock(SalesContractRepository.class);
    private final TaxRates taxRates = mock(TaxRates.class);
    private final ProductService products = mock(ProductService.class);
    /** What payment waived and the order kept (Q-19): the one source of the waiver, stubbed per test. */
    private final ShippingFeeWaivers waivers = mock(ShippingFeeWaivers.class);
    private final ShippingAddressChanges addressChanges = mock(ShippingAddressChanges.class);
    private final DeliveredShipmentsService service = new DeliveredShipmentsService(orders, contracts, taxRates,
            products, waivers, addressChanges,
            mock(com.stockflow.order.internal.domain.DeliveryFailureCases.class));
    private Order order;

    /**
     * 10 cups and 5 lids at 10% VAT, a plate fee for the cups and a shipping fee; S1 carries 6 cups, S2 the other 4 and
     * the lids, both handed over.
     */
    @BeforeEach
    void anOrderInTwoShipments() {
        order = Order.draft(OrderNumber.of(LocalDate.of(2026, 11, 2), 9), UUID.randomUUID(), UUID.randomUUID(),
                List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null).withTax(TEN),
                        Order.line(new Sku("LID-90"), 5, Money.vnd(20_000), null).withTax(TEN)), PLACED);
        order.attachFees(List.of(
                OrderFee.of(Identifiers.newId(), FeeKind.PLATE_FEE, new Sku("CUP-12OZ"), Money.vnd(500_000), TEN),
                OrderFee.of(Identifiers.newId(), FeeKind.SHIPPING_FEE, null, Money.vnd(150_000), TEN)));
        order.lines().forEach(line -> order.attachReservations(line.id(), List.of(UUID.randomUUID())));
        when(waivers.waivedOf(any())).thenReturn(BigDecimal.ZERO);
        order.decidePartialShipment(true);
        order.sendContract(STAFF, PLACED);
        order.contractSigned(false, false, STAFF, PLACED);
        order.chooseShippingWarehouse(HCM, true, STAFF, PLACED);
        order.release(HCM, "HCM", STAFF, PLACED);
        order.startPicking(STAFF, PLACED);
        order.markPacked(PLACED, STAFF);
        UUID cups = order.lines().get(0).id();
        UUID lids = order.lines().get(1).id();
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(cups, 6)), PLACED, STAFF,
                new ShipmentHandover.Carriage("SO-S1", 1, "Truck Co")), BigDecimal.ZERO);
        order.recordHandover(new ShipmentHandover(S2, List.of(new ShipmentHandover.Line(cups, 4),
                new ShipmentHandover.Line(lids, 5)), PLACED, STAFF), BigDecimal.ZERO);

        when(orders.findById(new OrderId(order.id().value()))).thenReturn(Optional.of(order));
        when(contracts.findLiveByOrderId(any())).thenReturn(Optional.empty());
        when(products.taxClassesOf(any())).thenReturn(Map.of("CUP-12OZ", TaxClass.STANDARD, "LID-90",
                TaxClass.REDUCED));
        when(products.nameForSku("CUP-12OZ")).thenReturn(Optional.of("Ly giay 12oz"));
        when(products.nameForSku("LID-90")).thenReturn(Optional.empty());
        when(taxRates.onDay(any())).thenReturn(Map.of("STANDARD", TEN, "REDUCED", new BigDecimal("5"), "EXEMPT",
                BigDecimal.ZERO));
    }

    private DeliveredShipment find(UUID shipmentId) {
        return service.find(order.id().value(), shipmentId).orElseThrow();
    }

    @Test
    @DisplayName("a shipment that is not delivered is not invoiced: handed over, failed, corrected, or unknown")
    void onlyADeliveredShipment() {
        assertThat(service.find(order.id().value(), S1)).as("handed over, not delivered").isEmpty();
        assertThat(service.find(UUID.randomUUID(), S1)).as("no such order").isEmpty();
        when(orders.findById(any())).thenReturn(Optional.empty());
        assertThat(service.find(UUID.randomUUID(), S1)).isEmpty();
        when(orders.findById(new OrderId(order.id().value()))).thenReturn(Optional.of(order));

        order.recordShipmentDelivered(S1, FIRST_DELIVERY, STAFF);
        assertThat(service.find(order.id().value(), S1)).isPresent();
        assertThat(service.find(order.id().value(), UUID.randomUUID())).as("not a shipment of the order").isEmpty();

        // 09 §4.3 step 5: a delivery reported wrongly is corrected to a failure - nothing to invoice any more.
        order.correctShipmentToFailed(S1, DeliveryFailureReason.CUSTOMER_ABSENT, null, FIRST_DELIVERY, STAFF);
        assertThat(service.find(order.id().value(), S1)).isEmpty();
    }

    @Test
    @DisplayName("the first delivery: its goods at the order's price, the fees whole, nothing delivered before it")
    void theFirstDelivery() {
        order.recordShipmentDelivered(S1, FIRST_DELIVERY, STAFF);

        DeliveredShipment delivered = find(S1);

        assertThat(delivered.orderNumber()).isEqualTo(order.orderNumber().value());
        assertThat(delivered.customerId()).isEqualTo(order.customerId());
        assertThat(delivered.shipmentCode()).isEqualTo("SO-S1");
        assertThat(delivered.deliveredAt()).isEqualTo(FIRST_DELIVERY);
        assertThat(delivered.currency()).isEqualTo("VND");
        assertThat(delivered.contractNumber()).isNull();
        assertThat(delivered.lines()).extracting(DeliveredShipment.Line::sku, DeliveredShipment.Line::name,
                DeliveredShipment.Line::cartons, DeliveredShipment.Line::units,
                line -> line.unitPrice().toPlainString(), line -> line.taxRate().toPlainString())
                .containsExactly(tuple("CUP-12OZ", "Ly giay 12oz", null, 6, "100000", "10"));
        assertThat(delivered.fees()).extracting(DeliveredShipment.Fee::kind, DeliveredShipment.Fee::sku,
                fee -> fee.amount().toPlainString()).containsExactly(
                tuple(FeeKind.PLATE_FEE, "CUP-12OZ", "500000"), tuple(FeeKind.SHIPPING_FEE, null, "150000"));
        assertThat(delivered.orderUnits()).isEqualTo(15);
        assertThat(delivered.unitsInShipment()).isEqualTo(6);
    }

    @Test
    @DisplayName("each delivery answers for itself: its own goods and time, the order's fees whole, no ranking")
    void aLaterDelivery() {
        // S2 is recorded first though the carrier says S1 arrived earlier: neither answer depends on the other.
        order.recordShipmentDelivered(S2, SECOND_DELIVERY, STAFF);
        DeliveredShipment alone = find(S2);
        order.recordShipmentDelivered(S1, FIRST_DELIVERY, STAFF);
        DeliveredShipment second = find(S2);
        assertThat(second).as("the same answer whatever else was delivered meanwhile").isEqualTo(alone);
        assertThat(second.unitsInShipment()).isEqualTo(9);
        assertThat(second.orderUnits()).isEqualTo(15);
        assertThat(second.fees()).as("the fees whole: which invoice carries them is the invoicing module's to say")
                .hasSize(2);
        assertThat(find(S1).deliveredAt()).isEqualTo(FIRST_DELIVERY);
        // A SKU without a product name is named by its code; without a carton unit it is counted in pieces.
        assertThat(second.lines()).extracting(DeliveredShipment.Line::sku, DeliveredShipment.Line::name,
                DeliveredShipment.Line::units).containsExactly(tuple("CUP-12OZ", "Ly giay 12oz", 4),
                tuple("LID-90", "LID-90", 5));
    }

    @Test
    @DisplayName("the VAT rate is the day of delivery's for the product's tax class, with the order's rate beside it")
    void theRateOfTheDayOfDelivery() {
        order.recordShipmentDelivered(S2, SECOND_DELIVERY, STAFF);
        // A reduction in force on 12/11 (Vietnam): STANDARD 8%. The lids' class is REDUCED: 5%, not the order's 10%.
        when(taxRates.onDay(LocalDate.of(2026, 11, 12))).thenReturn(Map.of("STANDARD", new BigDecimal("8"), "REDUCED",
                new BigDecimal("5"), "EXEMPT", BigDecimal.ZERO));

        DeliveredShipment delivered = find(S2);

        assertThat(delivered.lines()).extracting(DeliveredShipment.Line::sku,
                line -> line.taxRate().toPlainString(), line -> line.contractTaxRate().toPlainString())
                .containsExactly(tuple("CUP-12OZ", "8", "10.00"), tuple("LID-90", "5", "10.00"));
        assertThat(delivered.fees()).extracting(DeliveredShipment.Fee::kind, fee -> fee.taxRate().toPlainString(),
                fee -> fee.contractTaxRate().toPlainString()).containsExactly(
                // pricing round 2 item 2: the plate fee keeps the rate it was quoted at (its own, not its SKU's class);
                // the shipping fee, which names no product, STANDARD of the day (D31)
                tuple(FeeKind.PLATE_FEE, "10.00", "10.00"), tuple(FeeKind.SHIPPING_FEE, "8", "10.00"));
    }

    @Test
    @DisplayName("HĐ-7: an order of 2026 fixed at 8% - NĐ 174/2025's reduction - is invoiced at 8% for a delivery of "
            + "2026 and at the day's 10% for one of 2027, its 8% handed over beside it for the invoice to flag")
    void theReductionEndsWithTheYear() {
        BigDecimal eight = new BigDecimal("8");
        Order reduced = Order.draft(OrderNumber.of(LocalDate.of(2026, 11, 2), 11), UUID.randomUUID(),
                UUID.randomUUID(), List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null).withTax(eight)),
                PLACED);
        reduced.lines().forEach(line -> reduced.attachReservations(line.id(), List.of(UUID.randomUUID())));
        reduced.decidePartialShipment(true);
        reduced.sendContract(STAFF, PLACED);
        reduced.contractSigned(false, false, STAFF, PLACED);
        reduced.chooseShippingWarehouse(HCM, true, STAFF, PLACED);
        reduced.release(HCM, "HCM", STAFF, PLACED);
        reduced.startPicking(STAFF, PLACED);
        reduced.markPacked(PLACED, STAFF);
        UUID cups = reduced.lines().getFirst().id();
        UUID inDecember = UUID.randomUUID();
        UUID inJanuary = UUID.randomUUID();
        reduced.recordHandover(new ShipmentHandover(inDecember, List.of(new ShipmentHandover.Line(cups, 6)), PLACED,
                STAFF), BigDecimal.ZERO);
        reduced.recordHandover(new ShipmentHandover(inJanuary, List.of(new ShipmentHandover.Line(cups, 4)), PLACED,
                STAFF), BigDecimal.ZERO);
        // 31/12/2026 and 02/01/2027 in Vietnam.
        reduced.recordShipmentDelivered(inDecember, Instant.parse("2026-12-31T03:00:00Z"), STAFF);
        reduced.recordShipmentDelivered(inJanuary, Instant.parse("2027-01-01T17:30:00Z"), STAFF);
        when(orders.findById(new OrderId(reduced.id().value()))).thenReturn(Optional.of(reduced));
        when(taxRates.onDay(LocalDate.of(2026, 12, 31))).thenReturn(Map.of("STANDARD", eight, "REDUCED",
                new BigDecimal("5"), "EXEMPT", BigDecimal.ZERO));
        when(taxRates.onDay(LocalDate.of(2027, 1, 2))).thenReturn(Map.of("STANDARD", TEN, "REDUCED",
                new BigDecimal("5"), "EXEMPT", BigDecimal.ZERO));

        DeliveredShipment.Line december = service.find(reduced.id().value(), inDecember).orElseThrow().lines()
                .getFirst();
        DeliveredShipment.Line january = service.find(reduced.id().value(), inJanuary).orElseThrow().lines()
                .getFirst();

        assertThat(december.taxRate()).isEqualByComparingTo("8");
        assertThat(december.contractTaxRate()).isEqualByComparingTo("8");
        assertThat(january.taxRate()).as("the law's rate of the day wins").isEqualByComparingTo("10");
        assertThat(january.contractTaxRate()).as("the contract's, for the invoice to flag").isEqualByComparingTo("8");
    }

    @Test
    @DisplayName("BE-31 (Q-21): a SKU whose product has no tax class is taxed at the highest rate, 10%, and says its "
            + "class is unknown - the plate fee keeps its own rate; the shipping fee is STANDARD and known")
    void noTaxClassIsTheHighestRateFlagged() {
        order.recordShipmentDelivered(S1, FIRST_DELIVERY, STAFF);
        when(products.taxClassesOf(any())).thenReturn(Map.of());
        when(taxRates.onDay(any())).thenReturn(Map.of("STANDARD", new BigDecimal("8")));

        DeliveredShipment delivered = find(S1);

        assertThat(delivered.lines().getFirst().taxRate()).isEqualByComparingTo("10");
        assertThat(delivered.lines().getFirst().taxClassUnknown()).isTrue();
        // Pricing round 2 item 2: the plate fee takes the rate it was quoted at, whatever its SKU's class.
        assertThat(delivered.fees().get(0).taxRate()).as("the plate fee's own rate").isEqualByComparingTo("10");
        assertThat(delivered.fees().get(0).taxClassUnknown()).isFalse();
        assertThat(delivered.fees().get(1).taxRate()).as("the shipping fee is STANDARD").isEqualByComparingTo("8");
        assertThat(delivered.fees().get(1).taxClassUnknown()).isFalse();
    }

    @Test
    @DisplayName("BE-31 (Q-21): no tax class never takes the order's rate - an order quoted at NĐ 174's 8% is invoiced "
            + "at 10% for an unclassed product, flagged, the 8% handed over beside it")
    void noTaxClassNeverTakesTheOrdersRate() {
        BigDecimal eight = new BigDecimal("8");
        Order quoted = Order.draft(OrderNumber.of(LocalDate.of(2026, 11, 2), 12), UUID.randomUUID(), UUID.randomUUID(),
                List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null).withTax(eight)), PLACED);
        quoted.lines().forEach(line -> quoted.attachReservations(line.id(), List.of(UUID.randomUUID())));
        quoted.sendContract(STAFF, PLACED);
        quoted.contractSigned(false, false, STAFF, PLACED);
        quoted.chooseShippingWarehouse(HCM, true, STAFF, PLACED);
        quoted.release(HCM, "HCM", STAFF, PLACED);
        quoted.startPicking(STAFF, PLACED);
        quoted.markPacked(PLACED, STAFF);
        UUID shipment = UUID.randomUUID();
        quoted.recordHandover(new ShipmentHandover(shipment,
                List.of(new ShipmentHandover.Line(quoted.lines().getFirst().id(), 10)), PLACED, STAFF), BigDecimal.ZERO);
        quoted.recordShipmentDelivered(shipment, FIRST_DELIVERY, STAFF);
        when(orders.findById(new OrderId(quoted.id().value()))).thenReturn(Optional.of(quoted));
        when(taxRates.onDay(any())).thenReturn(Map.of("STANDARD", eight));

        DeliveredShipment.Line classed = service.find(quoted.id().value(), shipment).orElseThrow().lines().getFirst();
        assertThat(classed.taxRate()).as("a known class: the day's rate").isEqualByComparingTo("8");
        assertThat(classed.taxClassUnknown()).isFalse();

        when(products.taxClassesOf(any())).thenReturn(Map.of());
        DeliveredShipment.Line unclassed = service.find(quoted.id().value(), shipment).orElseThrow().lines()
                .getFirst();
        assertThat(unclassed.taxRate()).isEqualByComparingTo("10");
        assertThat(unclassed.contractTaxRate()).isEqualByComparingTo("8");
        assertThat(unclassed.taxClassUnknown()).isTrue();
    }

    @Test
    @DisplayName("review finding 4: no rate on the order - the class's rate of the day, and with no class the highest "
            + "rate, never 0%; the order's rate handed over as missing")
    void noRateAnywhereIsNotZeroPercent() {
        Order plain = Order.draft(OrderNumber.of(LocalDate.of(2026, 11, 2), 10), UUID.randomUUID(), UUID.randomUUID(),
                List.of(Order.line(new Sku("CUP-12OZ"), 10, Money.vnd(100_000), null)), PLACED);
        plain.lines().forEach(line -> plain.attachReservations(line.id(), List.of(UUID.randomUUID())));
        plain.sendContract(STAFF, PLACED);
        plain.contractSigned(false, false, STAFF, PLACED);
        plain.chooseShippingWarehouse(HCM, true, STAFF, PLACED);
        plain.release(HCM, "HCM", STAFF, PLACED);
        plain.startPicking(STAFF, PLACED);
        plain.markPacked(PLACED, STAFF);
        UUID shipment = UUID.randomUUID();
        plain.recordHandover(new ShipmentHandover(shipment,
                List.of(new ShipmentHandover.Line(plain.lines().getFirst().id(), 10)), PLACED, STAFF), BigDecimal.ZERO);
        plain.recordShipmentDelivered(shipment, FIRST_DELIVERY, STAFF);
        when(orders.findById(new OrderId(plain.id().value()))).thenReturn(Optional.of(plain));
        when(taxRates.onDay(any())).thenReturn(Map.of("STANDARD", new BigDecimal("8")));

        // The product has a class: the day's rate of that class, and still no rate from the order.
        DeliveredShipment.Line classed = service.find(plain.id().value(), shipment).orElseThrow().lines().getFirst();
        assertThat(classed.taxRate()).isEqualByComparingTo("8");
        assertThat(classed.contractTaxRate()).as("the order fixed none: the invoice flags it").isNull();

        // No class either: the highest rate (Q-21), flagged. 0% would be a rate of its own, not "no VAT".
        when(products.taxClassesOf(any())).thenReturn(Map.of());
        DeliveredShipment.Line unclassed = service.find(plain.id().value(), shipment).orElseThrow().lines().getFirst();
        assertThat(unclassed.taxRate()).isEqualByComparingTo("10");
        assertThat(unclassed.taxClassUnknown()).isTrue();
        assertThat(unclassed.contractTaxRate()).isNull();
    }

    @Test
    @DisplayName("Q-19 (owner 2026-11-23): the waiver every invoice of the order is told is payment's, as the order "
            + "kept it - not a share recomputed from the shipments; the order's goods value goes with every delivery")
    void theWaiverIsPaymentsStoredFigure() {
        assertThat(service.shippingFeeWaiver(order).waived()).as("nothing came back").isZero();

        order.recordShipmentDelivered(S1, FIRST_DELIVERY, STAFF);
        order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, SECOND_DELIVERY, STAFF);
        order.recordShipmentReturned(S2, SECOND_DELIVERY, STAFF);
        // Its return receipt confirmed (Q-7): S2's units close now, and payment settles them in the same transaction,
        // waiving S2's share: 165,000 x 550,000 / 1,210,000 = 75,000, which the order keeps.
        order.closeReturnedShipment(S2, SECOND_DELIVERY, SECOND_DELIVERY, STAFF);
        when(waivers.waivedOf(order.id().value())).thenReturn(new BigDecimal("75000"));

        ShippingFeeWaiver waiver = service.shippingFeeWaiver(order);
        assertThat(waiver.waived()).isEqualByComparingTo("75000");
        assertThat(waiver.feeGross()).as("the fee line with VAT").isEqualByComparingTo("165000");
        DeliveredShipment delivered = find(S1);
        assertThat(delivered.shippingFeeWaiver()).as("the delivered shipment's invoice is told").isEqualTo(waiver);
        assertThat(delivered.orderGoodsValue()).as("what is left to deliver: the 6 cups of S1, 600,000 before tax")
                .isEqualByComparingTo("600000");
        assertThat(delivered.goodsValue()).isEqualByComparingTo("600000");
        assertThat(service.shippingFee(order.id().value(), SECOND_DELIVERY).orElseThrow().shippingFeeWaiver())
                .as("so is the invoice of the order's rest").isEqualTo(waiver);
        assertThat(service.orderFees(order.id().value(), SECOND_DELIVERY).orElseThrow().shippingFeeWaiver())
                .isEqualTo(waiver);
    }

    @Test
    @DisplayName("Q-19: a waiver the shipments' statuses cannot show - a shipment closed as lost, a closure of the "
            + "rest (Q-19 edge) - still reaches the invoice, because it is read from what payment answered")
    void aWaiverNoShipmentStatusShowsStillCounts() {
        order.recordShipmentDelivered(S1, FIRST_DELIVERY, STAFF);
        // S2 is still DELIVERY_FAILED - closed as lost, not RETURNED - and payment waived its share all the same.
        order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, SECOND_DELIVERY, STAFF);
        when(waivers.waivedOf(order.id().value())).thenReturn(new BigDecimal("75000"));

        assertThat(service.shippingFeeWaiver(order).waived()).isEqualByComparingTo("75000");
    }

    @Test
    @DisplayName("Q-19: every shipment brought back waives the whole shipping fee, to the dong; the plate fee is kept; "
            + "a waiver is never more than the fee line")
    void everyShipmentBackWaivesTheWholeFee() {
        order.recordShipmentDeliveryFailed(S1, DeliveryFailureReason.CUSTOMER_ABSENT, null, FIRST_DELIVERY, STAFF);
        order.recordShipmentReturned(S1, FIRST_DELIVERY, STAFF);
        order.recordShipmentDeliveryFailed(S2, DeliveryFailureReason.CUSTOMER_ABSENT, null, SECOND_DELIVERY, STAFF);
        order.recordShipmentReturned(S2, SECOND_DELIVERY, STAFF);
        when(waivers.waivedOf(order.id().value())).thenReturn(new BigDecimal("165000"));

        assertThat(service.orderFees(order.id().value(), SECOND_DELIVERY).orElseThrow())
                .satisfies(fees -> {
                    assertThat(fees.shippingFeeWaiver().waived()).isEqualByComparingTo("165000");
                    assertThat(fees.shippingFeeWaiver().feeGross()).isEqualByComparingTo("165000");
                    assertThat(fees.plateFees()).as("the plate fee is kept (BE-62)").extracting(
                            DeliveredShipment.Fee::sku).containsExactly("CUP-12OZ");
                });

        // A fee line lowered after payment waived the old one: the invoice is told the fee, never a negative rest.
        when(waivers.waivedOf(order.id().value())).thenReturn(new BigDecimal("200000"));
        assertThat(service.shippingFeeWaiver(order).waived()).isEqualByComparingTo("165000");
    }

    // ---- HOP-DONG-API-2 C3.2: the address-change surcharges ---------------------------------------------------------

    private static ShippingAddressChanges.SignedChange change(Instant at, String surcharge, String rate, String tax) {
        return new ShippingAddressChanges.SignedChange(UUID.randomUUID(), null, null, at,
                new BigDecimal(surcharge), rate == null ? null : new BigDecimal(rate),
                tax == null ? null : new BigDecimal(tax));
    }

    @Test
    @DisplayName("C3.2: a delivery hands over the surcharges above 0, oldest first, at the delivery day's STANDARD rate "
            + "beside the rate fixed on each change")
    void aDeliveryHandsOverTheSurchargesOldestFirst() {
        ShippingAddressChanges.SignedChange older = change(PLACED, "1000000", "8", "80000");
        ShippingAddressChanges.SignedChange none = change(PLACED.plusSeconds(60), "0", null, null);
        ShippingAddressChanges.SignedChange newer = change(PLACED.plusSeconds(120), "500000", "10", "50000");
        when(addressChanges.signedChanges(order.id().value())).thenReturn(List.of(older, none, newer));
        order.recordShipmentDelivered(S1, FIRST_DELIVERY, STAFF);

        DeliveredShipment delivered = find(S1);

        assertThat(delivered.addressChangeFees()).extracting(DeliveredShipment.AddressChangeFee::addressChangeId)
                .containsExactly(older.id(), newer.id());
        assertThat(delivered.addressChangeFees().getFirst()).satisfies(fee -> {
            assertThat(fee.amount()).isEqualByComparingTo("1000000");
            assertThat(fee.taxRate()).as("the delivery day's STANDARD").isEqualByComparingTo("10");
            assertThat(fee.contractTaxRate()).as("fixed on the change").isEqualByComparingTo("8");
            assertThat(fee.changedOn()).isEqualTo(LocalDate.of(2026, 11, 2));
        });

        OrderShippingFee fees = service.orderFees(order.id().value(), SECOND_DELIVERY).orElseThrow();
        assertThat(fees.addressChangeFees()).hasSize(2);
        assertThat(service.shippingFee(order.id().value(), SECOND_DELIVERY).orElseThrow().addressChangeFees())
                .as("shippingFee is unchanged").isEmpty();
    }

    @Test
    @DisplayName("C3.2: an order whose only fees are surcharges answers orderFees; a CANCELLED order hands over none")
    void surchargeOnlyOrdersAnswerAndCancelledOrdersCarryNone() {
        Order bare = mock(Order.class);
        UUID id = UUID.randomUUID();
        when(bare.id()).thenReturn(new OrderId(id));
        when(bare.orderNumber()).thenReturn(OrderNumber.of(LocalDate.of(2026, 11, 2), 10));
        when(bare.fees()).thenReturn(List.of());
        when(bare.lines()).thenReturn(List.of());
        when(bare.shipments()).thenReturn(List.of());
        when(bare.status()).thenReturn(com.stockflow.order.api.OrderStatus.CONFIRMED);
        when(orders.findById(new OrderId(id))).thenReturn(Optional.of(bare));
        when(addressChanges.signedChanges(id)).thenReturn(List.of(change(PLACED, "1000000", "10", "100000")));

        OrderShippingFee fees = service.orderFees(id, SECOND_DELIVERY).orElseThrow();
        assertThat(fees.fee()).isNull();
        assertThat(fees.plateFees()).isEmpty();
        assertThat(fees.addressChangeFees()).singleElement()
                .satisfies(fee -> assertThat(fee.amount()).isEqualByComparingTo("1000000"));

        when(bare.status()).thenReturn(com.stockflow.order.api.OrderStatus.CANCELLED);
        assertThat(service.orderFees(id, SECOND_DELIVERY)).as("cancelled: nothing to invoice").isEmpty();

        when(bare.status()).thenReturn(com.stockflow.order.api.OrderStatus.CONFIRMED);
        when(addressChanges.signedChanges(id)).thenReturn(List.of(change(PLACED, "0", null, null)));
        assertThat(service.orderFees(id, SECOND_DELIVERY)).as("surcharge 0: no fee at all").isEmpty();
    }
}
