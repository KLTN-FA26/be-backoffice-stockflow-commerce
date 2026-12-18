package com.stockflow.order.internal.repository;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.order.internal.domain.PricingDeliveryAddress;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.PricingRequestSource;
import com.stockflow.order.internal.domain.PricingRequestStatus;
import com.stockflow.order.internal.domain.PricingRoute;
import com.stockflow.order.internal.entity.PricingRequestJpaEntity;
import com.stockflow.order.internal.entity.PricingRequestLineJpaEntity;
import com.stockflow.order.internal.entity.PricingRequestRouteJpaEntity;

import java.util.Collection;
import java.util.List;

/** The pricing request tables to the pure {@link PricingRequest} and back (V20270421000100). */
public final class PricingRequestPersistenceMapper {

    private PricingRequestPersistenceMapper() {
    }

    public static PricingRequest toDomain(PricingRequestJpaEntity row, Collection<PricingRequestRouteJpaEntity> routes) {
        PricingDeliveryAddress address = new PricingDeliveryAddress(row.getDeliveryAddressId(), row.getRecipientName(),
                row.getPhone(), row.getLine1(), row.getLine2(), row.getWardCode(), row.getWardName(),
                row.getProvinceCode(), row.getProvinceName(), row.getCountryCode(), row.getPostalCode(),
                GeoPoint.ofNullable(row.getLatitude(), row.getLongitude(), row.getGeoSource()));
        List<PricingRequestLine> lines = row.getLines().stream().map(PricingRequestPersistenceMapper::toDomain).toList();
        List<PricingRoute> versions = routes.stream().filter(r -> r.getPricingRequestId().equals(row.getId()))
                .map(PricingRequestPersistenceMapper::toDomain).toList();
        return new PricingRequest(row.getId(), row.getRequestNumber(), row.getRevisionNo(), row.getRootId(),
                row.getRevisionOfId(), row.getCustomerId(), row.getProjectId(),
                PricingRequestSource.valueOf(row.getSource()), row.getSourceQuoteRequestId(),
                row.getRequotedFromQuoteId(), row.getRequotedFromOrderId(), row.getAmendsOrderId(),
                PricingRequestStatus.valueOf(row.getStatus()), row.getBatchCount(), row.getRequestedDeliveryDate(),
                row.getDeliveryDates(), address, row.getSalesNote(), row.getBelowMoqNote(), row.getConfirmedBy(), row.getConfirmedAt(), lines,
                versions, row.getFingerprint(), row.getRouteDueAt(), row.getRouteRemindedAt(),
                row.getRouteOverdueNotifiedAt(), row.getCostDueAt(), row.getCostRemindedAt(),
                row.getCostOverdueNotifiedAt(), row.getCostedAt(), row.getCostedBy(), row.getCostsReusedFromId(),
                row.getQuotedAt(), row.getReturnedAt(), row.getReturnedBy(),
                row.getReturnedFrom() == null ? null : PricingRequest.Step.valueOf(row.getReturnedFrom()),
                row.getReturnReason(), row.getCancelledAt(), row.getCancelledBy(), row.getCancelReason(),
                row.getSupersededAt(), row.getSupersededById(), row.getRevisionReason(), row.getVersion());
    }

    static PricingRequestLine toDomain(PricingRequestLineJpaEntity row) {
        return new PricingRequestLine(row.getId(), row.getLineNo(), row.getCustomerSkuId(), row.getSku(),
                row.getDesignSnapshotId(), row.getDesignId(), row.getUomConversionId(), row.getUnitsPerCarton(),
                row.getCartons(), row.getBatchCartons(), row.getAmendsOrderLineId());
    }

    static PricingRoute toDomain(PricingRequestRouteJpaEntity row) {
        return new PricingRoute(row.getId(), row.getRouteNo(), row.getWarehouseId(), row.getProductionNote(),
                PricingRoute.Cause.valueOf(row.getCause()), row.getRouteChangeRequestId(), row.getLockedBy(),
                row.getLockedAt(), row.getLines().stream()
                        .map(l -> new PricingRoute.RouteLine(l.getPricingRequestLineId(), l.getProducerId())).toList());
    }

    /**
     * A new request's row as it is born - AWAITING_ROUTE, nothing routed, costed or ended - with its lines; what
     * happened to it in the same transaction is {@link #apply}'d after the insert is flushed.
     */
    public static PricingRequestJpaEntity toNewRow(PricingRequest r) {
        PricingRequestJpaEntity row = new PricingRequestJpaEntity(r.id(), r.requestNumber(), r.revisionNo(), r.rootId(),
                r.revisionOfId(), r.customerId(), r.projectId(), r.source().name(), r.sourceQuoteRequestId(),
                r.requotedFromQuoteId(), r.requotedFromOrderId(), r.amendsOrderId(),
                PricingRequestStatus.AWAITING_ROUTE.name(), r.batchCount(), r.requestedDeliveryDate(),
                r.deliveryDates(), r.confirmedBy(), r.confirmedAt(), r.routeDueAt(), r.salesNote(), r.revisionReason());
        row.noteBelowMoq(r.belowMoqNote());
        PricingDeliveryAddress a = r.address();
        row.deliverTo(a.addressId(), a.recipientName(), a.phone(), a.line1(), a.line2(), a.wardCode(), a.wardName(),
                a.provinceCode(), a.provinceName(), a.countryCode(), a.postalCode(),
                a.geo() == null ? null : a.geo().latitude(), a.geo() == null ? null : a.geo().longitude(),
                a.geo() == null ? null : a.geo().source().name());
        for (PricingRequestLine line : r.lines()) {
            row.addLine(new PricingRequestLineJpaEntity(line.id(), line.lineNo(), line.customerSkuId(), line.sku(),
                    line.designSnapshotId(), line.designId(), line.uomConversionId(), line.unitsPerCarton(),
                    line.cartons(), line.batchCartons(), line.amendsOrderLineId()));
        }
        return row;
    }

    /** The request's status, route pointer and moments onto its row. */
    public static void apply(PricingRequest r, PricingRequestJpaEntity row) {
        row.apply(r.status().name(), r.currentRoute().map(PricingRoute::id).orElse(null), r.fingerprint(),
                r.routeRemindedAt(), r.routeOverdueNotifiedAt(), r.costDueAt(), r.costRemindedAt(),
                r.costOverdueNotifiedAt(), r.costedAt(), r.costedBy(), r.costsReusedFromId(), r.quotedAt(),
                r.returnedAt(), r.returnedBy(), r.returnedFrom() == null ? null : r.returnedFrom().name(),
                r.returnReason(), r.cancelledAt(), r.cancelledBy(), r.cancelReason(), r.supersededAt(),
                r.supersededById());
    }

    /** A route version's row with its lines. */
    public static PricingRequestRouteJpaEntity toNewRow(PricingRequest r, PricingRoute route) {
        return new PricingRequestRouteJpaEntity(route.id(), r.id(), route.routeNo(), route.warehouseId(),
                route.productionNote(), route.cause().name(), route.routeChangeRequestId(), route.lockedBy(),
                route.lockedAt(), route.lines().stream()
                        .map(l -> new PricingRequestRouteJpaEntity.Line(l.pricingRequestLineId(), l.producerId()))
                        .toList());
    }
}
