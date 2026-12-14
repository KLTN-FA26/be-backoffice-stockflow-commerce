package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.order.api.DeliveredShipment;
import com.stockflow.order.api.DeliveredShipments;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderShipmentStatus;
import com.stockflow.order.api.OrderShippingFee;
import com.stockflow.order.api.ShippingFeeWaiver;
import com.stockflow.order.api.ShippingFeeWaivers;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderFee;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.OrderShipment;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.TaxRates;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.TaxClass;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Answers the e-invoice's question about a delivered shipment (WF-05 E2, {@link DeliveredShipments}): the goods at the
 * order's prices, the order's fees, and the VAT rate of the day of delivery.
 *
 * <p><b>The rate is looked up, the price is not.</b> A line's price is what the customer agreed to and stays the
 * order's (14 BR-06). Its VAT rate is the law's on the day the goods change hands: an order placed at 10% and delivered
 * during a reduction to 8% is invoiced at 8%. So the rate comes from {@code ordering.tax_rate} for that day
 * ({@link TaxRates#onDay}) by the SKU's product tax class, and the rate the order fixed is handed over beside it for
 * the invoice to flag a difference. A SKU whose product has no tax class keeps the order's rate; a fee without one
 * takes STANDARD, as on a quote (D31).</p>
 *
 * <p>Nothing here ranks the order's deliveries. A shipment's delivery time is the carrier's, and a delivery that
 * happened earlier can be recorded later, so "delivered before this one" read from those times would change after an
 * invoice was drawn up from it. Which invoice is the order's first is the invoicing module's to say, from its own
 * invoices.</p>
 *
 * <p><b>Address-change surcharges</b> (HOP-DONG-API-2 §C3.2) are handed over whole, oldest first, with the day's STANDARD
 * rate beside the rate fixed on the change - taxed as the shipping fee line is. A CANCELLED order hands over none: its
 * unpaid surcharge is cancelled with it (§C3.1), and no trip to the new address was made.</p>
 */
@Service
class DeliveredShipmentsService implements DeliveredShipments {

    private final OrderRepository orders;
    private final SalesContractRepository contracts;
    private final TaxRates taxRates;
    private final ProductService products;
    private final ShippingFeeWaivers waivers;
    private final ShippingAddressChanges addressChanges;
    private final com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures;

    DeliveredShipmentsService(OrderRepository orders, SalesContractRepository contracts, TaxRates taxRates,
                              ProductService products, ShippingFeeWaivers waivers,
                              ShippingAddressChanges addressChanges,
                              com.stockflow.order.internal.domain.DeliveryFailureCases deliveryFailures) {
        this.deliveryFailures = deliveryFailures;
        this.addressChanges = addressChanges;
        this.orders = orders;
        this.contracts = contracts;
        this.taxRates = taxRates;
        this.products = products;
        this.waivers = waivers;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<DeliveredShipment> find(UUID orderId, UUID shipmentId) {
        Optional<Order> found = orders.findById(new OrderId(orderId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Order order = found.get();
        Optional<OrderShipment> delivered = order.shipments().stream()
                .filter(shipment -> shipment.id().equals(shipmentId)
                        && (shipment.status() == OrderShipmentStatus.DELIVERED
                            || shipment.status() == OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS))
                .findFirst();
        if (delivered.isEmpty()) {
            return Optional.empty();
        }
        OrderShipment shipment = delivered.get();
        Instant deliveredAt = shipment.outcomeAt();
        Map<UUID, Integer> carried = deliveredUnits(order, shipment);

        Set<String> skus = new LinkedHashSet<>();
        order.lines().forEach(line -> skus.add(line.sku().code()));
        order.fees().stream().filter(fee -> fee.sku() != null).forEach(fee -> skus.add(fee.sku().code()));
        Map<String, TaxClass> classes = products.taxClassesOf(skus);
        Map<String, BigDecimal> rates = taxRates.onDay(BusinessCalendar.date(deliveredAt));

        List<DeliveredShipment.Line> lines = new ArrayList<>();
        for (OrderLine line : order.lines()) {
            int units = carried.getOrDefault(line.id(), 0);
            if (units <= 0) {
                continue;
            }
            // Whole cartons leave the warehouse; a count that is not whole cartons is invoiced in pieces as it stands.
            boolean cartons = line.unitsPerCarton() != null && units % line.unitsPerCarton() == 0;
            TaxClass taxClass = classes.get(line.sku().code());
            lines.add(new DeliveredShipment.Line(line.id(), line.sku().code(),
                    products.nameForSku(line.sku().code()).orElse(line.sku().code()),
                    cartons ? units / line.unitsPerCarton() : null, cartons ? line.unitsPerCarton() : null, units,
                    line.unitPrice().amount(), rateOf(taxClass, rates, line.taxRate()), line.taxRate(),
                    taxClass == null));
        }
        List<DeliveredShipment.Fee> fees = new ArrayList<>();
        for (OrderFee fee : order.fees()) {
            TaxClass taxClass = fee.sku() == null ? TaxClass.valueOf(TaxRates.STANDARD) : classes.get(fee.sku().code());
            BigDecimal amount = fee.amount().amount();
            if (fee.kind() == FeeKind.CARTON_SURCHARGE) {
                // Pricing plan section 4: a carton surcharge goes with the cartons - this delivery's share only.
                amount = cartonSurchargeCarried(order, carried, fee.sku().code());
                if (amount.signum() <= 0) {
                    continue;
                }
            }
            if (fee.kind() == FeeKind.PLATE_FEE) {
                fees.add(plateFee(fee, amount));
                continue;
            }
            fees.add(new DeliveredShipment.Fee(fee.kind(), fee.sku() == null ? null : fee.sku().code(),
                    amount, rateOf(taxClass, rates, fee.taxRate()), fee.taxRate(), taxClass == null,
                    fee.kind() == FeeKind.CARTON_SURCHARGE ? cartonSurchargeReason(order, fee.sku().code()) : null));
        }

        String contractNumber = contracts.findLiveByOrderId(orderId).map(SalesContract::contractNumber).orElse(null);
        return Optional.of(new DeliveredShipment(orderId, order.orderNumber().value(), order.customerId(),
                contractNumber, shipmentId, shipment.carriage() == null ? null : shipment.carriage().shipmentCode(),
                shipment.deliveryBatchId(), deliveredAt, currency(order), lines, fees, orderUnits(order),
                units(carried), orderGoodsValue(order), shippingFeeWaiver(order),
                addressChangeFees(order, rates), redeliveryFees(order, shipment, rates), shippingBasis(order)));
    }

    /**
     * Pricing round 2 item 11: when every line the order still means to deliver carries its shipping surcharge per
     * carton - the quote derived the SHIPPING_FEE from them - the fee is shared by them, so each delivery's invoice
     * carries what its cartons were charged; null otherwise (a fee typed by hand is shared by goods value, Q-19).
     */
    static DeliveredShipment.ShippingBasis shippingBasis(Order order) {
        Map<UUID, BigDecimal> perUnit = new java.util.HashMap<>();
        BigDecimal basis = BigDecimal.ZERO;
        for (OrderLine line : order.lines()) {
            int open = line.quantity() - line.cancelledQuantity();
            if (open <= 0) {
                continue;
            }
            if (line.shippingSurchargePerCarton() == null || line.unitsPerCarton() == null) {
                return null;
            }
            perUnit.put(line.id(), line.shippingSurchargePerCarton()
                    .divide(BigDecimal.valueOf(line.unitsPerCarton()), 6, RoundingMode.HALF_UP));
            basis = basis.add(line.shippingSurchargePerCarton()
                    .multiply(BigDecimal.valueOf(Order.liveCartons(line))));
        }
        return basis.signum() > 0 ? new DeliveredShipment.ShippingBasis(basis, perUnit) : null;
    }

    /**
     * Pricing plan 2026-12-03 section 4: the surcharge per carton of {@code sku}'s lines times the whole cartons
     * {@code shipment} carried of them. Cartons never delivered (cancelled, closed with the rest) are never invoiced
     * here; D136 (the surcharge on the e-invoice) is open.
     */
    /** The reason of {@code sku}'s carton surcharge, the first surcharged line's (item 7); null when none. */
    static String cartonSurchargeReason(Order order, String sku) {
        return order.lines().stream().filter(line -> line.cartonSurcharge() != null
                && line.sku().code().equals(sku)).map(line -> line.cartonSurcharge().reason()).findFirst()
                .orElse(null);
    }

    /**
     * What the shipment delivered, in units per order line (P6; 21 §4.1): every unit it carried when it was delivered
     * whole, the cartons received times their count when it was delivered with exceptions - a carton refused or missing
     * is not invoiced.
     */
    static Map<UUID, Integer> deliveredUnits(Order order, OrderShipment shipment) {
        if (shipment.status() != OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS) {
            return shipment.quantities();
        }
        Map<UUID, Integer> units = new java.util.LinkedHashMap<>();
        for (OrderLine line : order.lines()) {
            Integer cartons = shipment.receivedCartons().get(line.id());
            if (cartons != null && cartons > 0) {
                units.put(line.id(), cartons * (line.unitsPerCarton() == null ? 1 : line.unitsPerCarton()));
            }
        }
        return units;
    }

    static BigDecimal cartonSurchargeCarried(Order order, Map<UUID, Integer> units, String sku) {
        BigDecimal carried = BigDecimal.ZERO;
        for (OrderLine line : order.lines()) {
            if (line.cartonSurcharge() == null || !line.sku().code().equals(sku) || line.unitsPerCarton() == null) {
                continue;
            }
            int cartons = units.getOrDefault(line.id(), 0) / line.unitsPerCarton();
            carried = carried.add(line.cartonSurcharge().perCarton().multiply(BigDecimal.valueOf(cartons)));
        }
        return carried;
    }

    /**
     * WF-05 redelivery spec PR 2 (21 BR-16): the redelivery fees this delivery's invoice may carry - first those of the
     * cases {@code shipment} carried again (opened at its handover: a fee above 0, decided since PR 2), then (owner
     * 2026-12-01) those of the order's redeliveries that never arrived, whose trip no delivery's invoice will carry:
     * the next goods invoice drawn takes them. Each at the day's STANDARD rate beside the rate fixed on its case; the
     * invoice keeps each case once ({@code FeeAllocation.redeliveriesToCarry}). Cases decided before PR 2 have no
     * {@code redelivery()} and are never invoiced (R5).
     */
    private List<DeliveredShipment.RedeliveryFee> redeliveryFees(Order order, OrderShipment shipment,
                                                                Map<String, BigDecimal> rates) {
        List<DeliveredShipment.RedeliveryFee> fees = new ArrayList<>(
                deliveryFailures.findByRedeliveryShipment(shipment.id()).stream()
                        .filter(c -> c.legacy() && c.redelivery() != null && c.failedTripFee() != null
                                && c.redelivery().charges() && c.redeliveryFeeCancelledAt() == null)
                        .map(c -> new DeliveredShipment.RedeliveryFee(c.id(), c.redelivery().feeNet(),
                                rateOf(TaxClass.valueOf(TaxRates.STANDARD), rates, c.redelivery().feeTaxRate()),
                                c.redelivery().feeTaxRate(), codeOf(shipment)))
                        .toList());
        // P8 (15 BR-35, 21 BR-16, GT-30): each decision of a GT case that delivered again on this shipment, with its fee.
        for (var failure : deliveryFailures.ofOrder(order.id().value())) {
            if (failure.legacy()) {
                continue;
            }
            failure.decisions().stream()
                    .filter(d -> d.charged() && !d.feeCancelled() && shipment.id().equals(d.redeliveryShipmentId()))
                    .forEach(d -> fees.add(decisionFee(failure.id(), d, rates, codeOf(shipment))));
        }
        fees.addAll(undeliveredRedeliveryFees(order, rates));
        return fees;
    }

    /** P8: the fee of a GT decision, at the day's STANDARD rate beside the rate fixed at the decision. */
    private DeliveredShipment.RedeliveryFee decisionFee(UUID caseId,
                                                        com.stockflow.order.internal.domain.DeliveryFailureDecision d,
                                                        Map<String, BigDecimal> rates, String tripCode) {
        return new DeliveredShipment.RedeliveryFee(caseId, d.feeNet(),
                rateOf(TaxClass.valueOf(TaxRates.STANDARD), rates, d.feeTaxRate()), d.feeTaxRate(), tripCode, d.id());
    }

    private static String codeOf(OrderShipment shipment) {
        return shipment == null || shipment.carriage() == null ? null : shipment.carriage().shipmentCode();
    }

    /**
     * The order's address-change surcharges above 0, oldest first, each at the STANDARD rate of the day asked about -
     * through the same {@link #rateOf} as the shipping fee - with the rate fixed on the change beside it. None for a
     * CANCELLED order.
     */
    private List<DeliveredShipment.AddressChangeFee> addressChangeFees(Order order, Map<String, BigDecimal> rates) {
        if (order.status() == com.stockflow.order.api.OrderStatus.CANCELLED) {
            return List.of();
        }
        return addressChanges.signedChanges(order.id().value()).stream()
                .filter(ShippingAddressChanges.SignedChange::surcharged)
                .map(change -> new DeliveredShipment.AddressChangeFee(change.id(),
                        BusinessCalendar.date(change.changedAt()), change.surcharge(),
                        rateOf(TaxClass.valueOf(TaxRates.STANDARD), rates, change.surchargeTaxRate()),
                        change.surchargeTaxRate()))
                .toList();
    }

    /**
     * The order's shipping fee waived because shipments of it ended undelivered, with VAT, and the fee line with VAT it
     * is a share of (WF-05 decision Q-19, owner 2026-11-23: a shipment the carrier brought back, or Sales closed as
     * lost, waives the fee in proportion to its goods' share of the order's goods value; an order that ends with
     * nothing delivered waives all of it). Invoicing invoices the fee less this ({@code FeeAllocation.shippingFeeOwed}),
     * so that it invoices what payment collects.
     *
     * <p><b>Payment's figure, not a second copy of its rule.</b> Payment works each waiver out as it settles a shipment
     * or a closure of the rest ({@code OrderSettlement.shippingFeeShare}) and the order keeps its answer on the shipment
     * and on the closure; {@link ShippingFeeWaivers#waivedOf} is their sum. Recomputing it here from the shipments'
     * statuses missed the closures' waivers (Q-19 edge), a shipment closed as lost, and a RETURNED shipment whose money
     * waits for its return receipt (Q-7) - and counted a lost-closed shipment as still pending. The sum is bounded by
     * the fee line, as the database bounds it ({@code V20261216000300}); the bound here only keeps a fee line edited
     * after the fact from producing a negative fee owed.</p>
     */
    ShippingFeeWaiver shippingFeeWaiver(Order order) {
        BigDecimal fee = order.fees().stream().filter(f -> f.kind() == FeeKind.SHIPPING_FEE)
                .map(f -> f.gross().amount()).reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(0, RoundingMode.HALF_UP);
        if (fee.signum() <= 0) {
            return ShippingFeeWaiver.NONE;
        }
        return new ShippingFeeWaiver(waivers.waivedOf(order.id().value()).min(fee), fee);
    }

    /**
     * What the goods the order means to deliver as it stands now are worth before tax - its lines less what was
     * closed, at their prices: what invoicing shares the shipping fee by (Q-19), as {@code orderUnits} counts them.
     */
    private static BigDecimal orderGoodsValue(Order order) {
        return order.lines().stream().map(line -> line.unitPrice().amount()
                .multiply(BigDecimal.valueOf(line.quantity() - line.cancelledQuantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * The shipping fee carries no SKU, so its rate is the day's STANDARD one - as on a delivery's invoice - and the
     * rate the order fixed is handed over beside it. The day is the one asked about - the day the order's rest was
     * closed, which is the date of the fee's invoice ({@code EInvoiceDrafts.drawUpShippingFeeRest}; owner's decision
     * on E0 M5) - not the last delivery's, which is handed over only as a fact about the order.
     */
    @Override
    @Transactional(readOnly = true)
    public Optional<OrderShippingFee> shippingFee(UUID orderId, Instant on) {
        Optional<Order> found = orders.findById(new OrderId(orderId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Order order = found.get();
        Optional<OrderFee> shipping = order.fees().stream()
                .filter(fee -> fee.kind() == FeeKind.SHIPPING_FEE && fee.amount().amount().signum() > 0)
                .findFirst();
        if (shipping.isEmpty()) {
            return Optional.empty();
        }
        OrderFee fee = shipping.get();
        Instant lastDeliveredAt = order.shipments().stream()
                .filter(shipment -> shipment.status() == OrderShipmentStatus.DELIVERED && shipment.outcomeAt() != null)
                .map(OrderShipment::outcomeAt)
                .max(Instant::compareTo)
                .orElse(null);
        Map<String, BigDecimal> rates = taxRates.onDay(BusinessCalendar.date(on));
        DeliveredShipment.Fee whole = new DeliveredShipment.Fee(FeeKind.SHIPPING_FEE, null, fee.amount().amount(),
                rateOf(TaxClass.valueOf(TaxRates.STANDARD), rates, fee.taxRate()), fee.taxRate());
        String contractNumber = contracts.findLiveByOrderId(orderId).map(SalesContract::contractNumber).orElse(null);
        return Optional.of(new OrderShippingFee(orderId, order.orderNumber().value(), order.customerId(),
                contractNumber, currency(order), whole, orderUnits(order), lastDeliveredAt, List.of(),
                shippingFeeWaiver(order)));
    }

    /**
     * The shipping fee as {@link #shippingFee} gives it, every plate fee above zero at its own rate (item 2, {@link
     * #plateFee}), and every address-change surcharge at the day's
     * STANDARD rate (§C3.2) - the fees the invoice of the rest of an order carries when no delivery did (WF-05 BE-62).
     * An order whose only fees are surcharges answers too.
     */
    @Override
    @Transactional(readOnly = true)
    public Optional<OrderShippingFee> orderFees(UUID orderId, Instant on) {
        Optional<Order> found = orders.findById(new OrderId(orderId));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Order order = found.get();
        Optional<OrderShippingFee> shipping = shippingFee(orderId, on);
        Map<String, BigDecimal> rates = taxRates.onDay(BusinessCalendar.date(on));
        List<DeliveredShipment.Fee> plates = new ArrayList<>();
        for (OrderFee fee : order.fees()) {
            if (fee.kind() != FeeKind.PLATE_FEE || fee.sku() == null || fee.amount().amount().signum() <= 0) {
                continue;
            }
            plates.add(plateFee(fee, fee.amount().amount()));
        }
        List<DeliveredShipment.AddressChangeFee> surcharges = addressChangeFees(order, rates);
        List<DeliveredShipment.RedeliveryFee> redeliveries = undeliveredRedeliveryFees(order, rates);
        if (shipping.isEmpty() && plates.isEmpty() && surcharges.isEmpty() && redeliveries.isEmpty()) {
            return Optional.empty();
        }
        if (shipping.isPresent()) {
            OrderShippingFee fee = shipping.get();
            return Optional.of(new OrderShippingFee(fee.orderId(), fee.orderNumber(), fee.customerId(),
                    fee.contractNumber(), fee.currency(), fee.fee(), fee.orderUnits(), fee.lastDeliveredAt(), plates,
                    fee.shippingFeeWaiver(), surcharges, redeliveries));
        }
        Instant lastDeliveredAt = order.shipments().stream()
                .filter(shipment -> shipment.status() == OrderShipmentStatus.DELIVERED && shipment.outcomeAt() != null)
                .map(OrderShipment::outcomeAt)
                .max(Instant::compareTo)
                .orElse(null);
        String contractNumber = contracts.findLiveByOrderId(orderId).map(SalesContract::contractNumber).orElse(null);
        return Optional.of(new OrderShippingFee(orderId, order.orderNumber().value(), order.customerId(),
                contractNumber, currency(order), null, orderUnits(order), lastDeliveredAt, plates,
                ShippingFeeWaiver.NONE, surcharges, redeliveries));
    }

    /**
     * WF-05 redelivery spec PR 2 (21 BR-16, owner 2026-12-01): the redelivery fees charged - their fee item opened at the
     * handover, the trip made - whose redelivery shipment never arrived: it came back (RETURNED) or its units were
     * closed as lost. Their own trip's invoice will never be drawn, and a charged carriage needs a VAT invoice: the
     * order's next goods invoice carries them, or, when no delivery follows, the invoice of its fee rest - at the day's
     * STANDARD rate beside the rate fixed on the case.
     */
    private List<DeliveredShipment.RedeliveryFee> undeliveredRedeliveryFees(Order order,
                                                                           Map<String, BigDecimal> rates) {
        Map<UUID, OrderShipment> shipments = new java.util.HashMap<>();
        order.shipments().forEach(s -> shipments.put(s.id(), s));
        List<DeliveredShipment.RedeliveryFee> gt = new ArrayList<>();
        for (var failure : deliveryFailures.ofOrder(order.id().value())) {
            if (failure.legacy()) {
                continue;
            }
            var decisions = failure.decisions();
            for (var d : decisions) {
                if (!d.charged() || d.feeCancelled()) {
                    // GT-44: a fee cancelled with its decision's withdrawal by Sales is never invoiced.
                    continue;
                }
                // P8 (21 BR-16): its trip will not arrive - withdrawn by the system when its ride left without it, the
                // case decided again or closed without it, or it came back / was lost - so the order's next goods
                // invoice carries it (or the rest).
                OrderShipment trip = d.redeliveryShipmentId() == null ? null : shipments.get(d.redeliveryShipmentId());
                boolean superseded = !d.equals(decisions.getLast()) || failure.status().isClosed();
                boolean noTrip = trip == null && (!d.inForce() || superseded);
                boolean tripEnded = trip != null && trip.status() != OrderShipmentStatus.DELIVERED
                        && trip.status() != OrderShipmentStatus.DELIVERED_WITH_EXCEPTIONS
                        && (trip.status() == OrderShipmentStatus.DELIVERY_FAILED || trip.isReturned()
                        || trip.unitsClosedAt() != null);
                if (noTrip || tripEnded) {
                    gt.add(decisionFee(failure.id(), d, rates, codeOf(trip)));
                }
            }
        }
        List<DeliveredShipment.RedeliveryFee> legacy = deliveryFailures.ofOrder(order.id().value()).stream()
                .filter(c -> c.legacy() && c.redelivery() != null && c.redelivery().charges()
                        && c.failedTripFee() != null && c.redeliveryFeeCancelledAt() == null)
                .filter(c -> {
                    OrderShipment trip = shipments.get(c.redeliveryShipmentId());
                    return trip != null && trip.status() != OrderShipmentStatus.DELIVERED
                            && (trip.isReturned() || trip.unitsClosedAt() != null);
                })
                .map(c -> new DeliveredShipment.RedeliveryFee(c.id(), c.redelivery().feeNet(),
                        rateOf(TaxClass.valueOf(TaxRates.STANDARD), rates, c.redelivery().feeTaxRate()),
                        c.redelivery().feeTaxRate(), codeOf(shipments.get(c.redeliveryShipmentId()))))
                .toList();
        List<DeliveredShipment.RedeliveryFee> all = new ArrayList<>(legacy);
        all.addAll(gt);
        return all;
    }

    /**
     * Pricing round 2 item 2: a plate fee is a service with a tax rate of its own, fixed on the quote (Sales typed ->
     * the plate-fee default table -> STANDARD, {@code PlateFeeDefaultService}), not the goods' class - the invoice takes
     * that rate (an order fee line always has one, {@code Vat.rate}); the SKU's tax class plays no part.
     */
    static DeliveredShipment.Fee plateFee(OrderFee fee, BigDecimal amount) {
        return new DeliveredShipment.Fee(fee.kind(), fee.sku().code(), amount, fee.taxRate(), fee.taxRate(), false);
    }

    private static long orderUnits(Order order) {
        return order.lines().stream().mapToLong(line -> line.quantity() - line.cancelledQuantity()).sum();
    }

    private static String currency(Order order) {
        return order.lines().isEmpty() ? "VND" : order.lines().getFirst().unitPrice().currency().getCurrencyCode();
    }

    private static long units(Map<UUID, Integer> carried) {
        return carried.values().stream().mapToLong(Integer::longValue).sum();
    }

    /**
     * The rate a product whose tax class is not known is taxed at: the highest rate, 10% (Luật Thuế giá trị gia tăng
     * 48/2024/QH15 Điều 9 khoản 4: goods whose rate cannot be determined take the highest). WF-05 Q-21.
     */
    static final BigDecimal HIGHEST_RATE = new BigDecimal("10.00");

    /**
     * The day's rate of the class.
     *
     * <p><b>No class</b> (the product was never given one, WF-05 BE-31, Q-21): the highest rate, {@link #HIGHEST_RATE},
     * and the line says its class is unknown ({@code taxClassUnknown}), which holds the draft back from the automatic
     * issue until the accountant looks. It used to take the order's own rate, silently: an order quoted at the 8% of
     * NĐ 174/2025 and delivered once the reduction ended went out at 8% without a flag. The law, not the quote,
     * decides a rate nobody can determine; a draft's rate never changes afterwards, so it is the right one from the
     * start (the accountant gives the product its class, voids the draft and draws it up again). Within a reduction
     * period the contract's lower rate then differs and is flagged as well.</p>
     *
     * <p><b>A known class without a rate that day</b>: the order's own rate; where the order fixed none either, the
     * day's STANDARD rate stands in - 0% is a rate of its own in law, not "no VAT", and an invoice must not go out at it
     * by default. The invoice flags every line whose order fixed no rate, so this guess is never issued without the
     * accountant.</p>
     */
    private static BigDecimal rateOf(TaxClass taxClass, Map<String, BigDecimal> rates, BigDecimal contractRate) {
        if (taxClass == null) {
            return HIGHEST_RATE;
        }
        BigDecimal ofDay = rates.get(taxClass.name());
        if (ofDay != null) {
            return ofDay;
        }
        if (contractRate != null) {
            return contractRate;
        }
        BigDecimal standard = rates.get(TaxRates.STANDARD);
        if (standard == null) {
            throw new IllegalStateException("ordering.tax_rate has no STANDARD rate");
        }
        return standard;
    }
}
