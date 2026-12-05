package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.LoadPlanStatus;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.service.LoadPlans.ParcelView;
import com.stockflow.fulfillment.internal.service.LoadPlans.PlanDetail;
import com.stockflow.fulfillment.internal.service.LoadPlans.VehicleSummary;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The loading sheet PDF of one vehicle of a load plan (kltn-docs 09 §4.2 step 5; {@link LoadingSheetDocument}), put
 * together from what the plan already answers - {@link LoadPlans#get} (the plan, its vehicles, the dispatch load each
 * confirmed vehicle became, its parcels and their orders) and {@link LoadPlans#layout} (the stored placements in loading
 * order) - so it shows exactly what the screens show, under the same checks: the caller's warehouses only (403
 * {@code OUT_OF_DATA_SCOPE}), 404 {@code LOAD_PLAN_NOT_FOUND} and {@code LOAD_PLAN_VEHICLE_NOT_FOUND}. The booking
 * (carrier, waybill, plate, driver) is the vehicle's dispatch load's, read here; a load called off shows none.
 *
 * <p>Printable only once the plan is CONFIRMED, and after it is DISPATCHED: the docs export the loading diagram when the
 * plan is confirmed (09 §4.2 step 5) and again when a vehicle is recalculated after a controlled cancellation (step 9),
 * and §5.3 gives a PLANNED plan only the 3D view, manual edits and recalculation - the diagram is not final until it is
 * confirmed and locked. A DRAFT plan has no diagram and a CANCELLED one is not loaded from. Any other status is 409
 * {@code INVALID_LOAD_PLAN_TRANSITION}.</p>
 */
@Service
@Transactional(readOnly = true)
public class LoadingSheetService {

    /** The PDF and the name it is offered under. */
    public record Pdf(String fileName, byte[] content) {
    }

    /** The plan statuses whose loading diagram is final: locked at confirmation, kept once the vehicles leave. */
    private static final Set<LoadPlanStatus> PRINTABLE = Set.of(LoadPlanStatus.CONFIRMED, LoadPlanStatus.DISPATCHED);

    private final LoadPlans plans;
    private final DispatchLoadJpaRepository loads;
    private final WarehouseService warehouses;
    private final ParcelContents contents;
    private final OrderService orders;
    private final LoadingSheetDocument document;
    private final Clock clock;

    LoadingSheetService(LoadPlans plans, DispatchLoadJpaRepository loads, WarehouseService warehouses,
                        ParcelContents contents, OrderService orders, LoadingSheetDocument document, Clock clock) {
        this.plans = plans;
        this.loads = loads;
        this.warehouses = warehouses;
        this.contents = contents;
        this.orders = orders;
        this.document = document;
        this.clock = clock;
    }

    /**
     * @param seq the vehicle's number in the plan
     * @throws BusinessException {@code LOAD_PLAN_NOT_FOUND}, {@code OUT_OF_DATA_SCOPE},
     *         {@code INVALID_LOAD_PLAN_TRANSITION} while the plan is not CONFIRMED or DISPATCHED,
     *         {@code LOAD_PLAN_VEHICLE_NOT_FOUND}
     */
    public Pdf loadingSheet(UUID loadPlanId, int seq) {
        PlanDetail plan = plans.get(loadPlanId);
        if (!PRINTABLE.contains(LoadPlanStatus.valueOf(plan.status()))) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_PLAN_TRANSITION, ("Load plan %s is %s: its loading "
                    + "sheet is final once it is confirmed").formatted(plan.code(), plan.status()));
        }
        Layout layout = plans.layout(loadPlanId, seq);
        Optional<VehicleSummary> vehicle = plan.vehicles().stream().filter(v -> v.seq() == seq).findFirst();
        String vehicleType = plan.vehicleTypes().stream()
                .filter(type -> vehicle.isPresent() && type.vehicleTypeId().equals(vehicle.get().vehicleTypeId()))
                .map(LoadPlans.VehicleTypeChoice::name).findFirst().orElse(null);
        Optional<DispatchLoadJpaEntity> load = vehicle.map(VehicleSummary::load)
                .flatMap(ref -> ref == null ? Optional.empty() : loads.findById(ref.loadId()))
                .filter(l -> l.getStatus() != LoadStatus.CANCELLED);

        Map<UUID, LoadPlans.ShipmentInPlan> shipmentById = new HashMap<>();
        plan.shipments().forEach(sh -> shipmentById.put(sh.shipmentId(), sh));
        Set<String> placed = new HashSet<>();
        layout.boxes().forEach(box -> placed.add(box.ref()));
        List<UUID> placedIds = plan.packages().stream().map(ParcelView::packageId)
                .filter(id -> placed.contains(id.toString())).toList();
        Map<UUID, ParcelContents.Carton> contents = this.contents.cartons(placedIds);
        Map<String, LoadingSheetDocument.Carton> cartons = new HashMap<>();
        Map<UUID, String> ordersOnBoard = new LinkedHashMap<>();
        for (ParcelView parcel : plan.packages()) {
            if (!placed.contains(parcel.packageId().toString())) {
                continue;
            }
            LoadPlans.ShipmentInPlan shipment = shipmentById.get(parcel.shipmentId());
            ParcelContents.Carton inside = contents.get(parcel.packageId());
            cartons.put(parcel.packageId().toString(), new LoadingSheetDocument.Carton(parcel.lpn(),
                    parcel.labelCode(), shipment == null ? null : shipment.orderNumber(), parcel.shipmentCode(),
                    parcel.productName(), inside == null ? null : inside.units()));
            if (shipment != null && shipment.orderId() != null) {
                ordersOnBoard.putIfAbsent(shipment.orderId(), shipment.orderNumber());
            }
        }
        Map<String, LoadingSheetDocument.Order> orders = new HashMap<>();
        ordersOnBoard.forEach((orderId, number) -> this.orders.findById(orderId).ifPresent(order -> {
            OrderSummary.AddressSummary address = order.shippingAddress();
            String recipient = address != null && address.recipientName() != null ? address.recipientName()
                    : order.contactName();
            orders.put(number, new LoadingSheetDocument.Order(number, recipient,
                    address == null ? null : addressLine(address)));
        }));
        String warehouse = warehouses.findWarehouse(plan.warehouseId()).map(WarehouseView::name).orElse(null);

        LoadingSheetDocument.Facts facts = new LoadingSheetDocument.Facts(plan.code(),
                load.map(DispatchLoadJpaEntity::getCode).orElse(null), vehicleType, plan.vehicles().size(),
                warehouse, load.map(DispatchLoadJpaEntity::getWaybillNo).orElse(null),
                load.map(DispatchLoadJpaEntity::getVehiclePlate).orElse(null),
                load.map(DispatchLoadJpaEntity::getDriverName).orElse(null),
                load.map(DispatchLoadJpaEntity::getDriverPhone).orElse(null), layout, cartons, orders,
                clock.instant());
        return new Pdf("loading-sheet-%s-vehicle%d.pdf".formatted(plan.code(), seq), document.render(facts));
    }

    /** The delivery address on one line, as the manifest writes it. */
    private static String addressLine(OrderSummary.AddressSummary a) {
        return Stream.of(a.line1(), a.line2(), a.wardName(), a.provinceName())
                .filter(part -> part != null && !part.isBlank()).collect(Collectors.joining(", "));
    }
}
