package com.stockflow.fulfillment.internal.controller;

import com.stockflow.fulfillment.internal.controller.dto.CartonCheckQueueRowResponse;
import com.stockflow.fulfillment.internal.controller.dto.CartonCheckSessionResponse;
import com.stockflow.fulfillment.internal.controller.dto.ScanPreviewResponse;
import com.stockflow.fulfillment.internal.service.CartonChecks;
import com.stockflow.fulfillment.internal.service.ScanPreviews;
import org.springframework.stereotype.Component;

/** The check station's views to their wire format (team plan 4C-6). */
@Component
class CartonCheckWebMapper {

    CartonCheckQueueRowResponse toResponse(CartonChecks.QueueRow row) {
        return new CartonCheckQueueRowResponse(row.taskId(), row.orderId(), row.orderNumber(), row.warehouseId(),
                row.status(), row.pickedAt(), row.pickerName(), row.startedBy(), row.startedByName(), row.startedAt(),
                row.cartonCount(), row.checkedCount(), row.labeledCount(), row.shipmentCount(), row.taskNumber(),
                row.warehouseCode(), row.warehouseName(), row.holdReason());
    }

    ScanPreviewResponse toResponse(ScanPreviews.Preview preview) {
        return new ScanPreviewResponse(preview.kind().name(), preview.code(), preview.lpn(), preview.labelCode(),
                preview.scannedVersion(), preview.currentVersion(), preview.current(), preview.orderNumber(),
                preview.packageNo(), preview.sku(), preview.quantity(), preview.cartonStatus(), preview.shipmentCode(),
                preview.loadCode(), preview.inThisContext());
    }

    CartonCheckSessionResponse toResponse(CartonChecks.Session session) {
        return new CartonCheckSessionResponse(session.taskId(), session.orderId(), session.orderNumber(),
                session.warehouseId(), session.status(), session.startedBy(), session.startedByName(),
                session.startedAt(), session.completedAt(), session.orderLocked(),
                session.lines().stream().map(l -> new CartonCheckSessionResponse.Line(l.orderLineId(), l.sku(),
                        l.wantedUnits(), l.cartons(), l.checkedCartons(), l.labeledCartons(), l.removedCartons(),
                        l.shippedCartons(), l.labeledUnits(), l.missingUnits())).toList(),
                session.cartons().stream().map(c -> new CartonCheckSessionResponse.Carton(c.packageId(),
                        c.packageNo(), c.labelCode(), c.lpn(), c.pickLineId(), c.orderLineId(), c.sku(),
                        c.lotNumber(), c.quantity(), c.status(), c.checkedAt(), c.labeledAt(), c.labelVersion(),
                        c.lengthCm(), c.widthCm(), c.heightCm(), c.weightKg(), c.dimWeightKg(), c.rotatable(),
                        c.shipmentId(), c.removalReason(), c.removalNote(), c.labelBarcode(), c.labelVerified(),
                        c.labelVerifiedAt(), c.needsReprint(), c.labelPrintedAt())).toList(),
                session.shipments().stream().map(s -> new CartonCheckSessionResponse.Shipment(s.shipmentId(),
                        s.code(), s.status(), s.packageCount(), s.partial(), s.partialNote(), s.readyAt())).toList(),
                session.paymentDue() == null ? null : new CartonCheckSessionResponse.PaymentDue(
                        session.paymentDue().amount(), session.paymentDue().currency()),
                session.skusWithoutCartonSpec(), session.holdReason(), session.labelsToPrint(), session.labelMatch(),
                printSet(session.printSet()), printSet(session.printSetCreated()), session.printSetStale(),
                session.printSetHistory().stream().map(CartonCheckWebMapper::printSet).toList());
    }

    private static CartonCheckSessionResponse.PrintSet printSet(CartonChecks.PrintSet printed) {
        return printed == null ? null
                : new CartonCheckSessionResponse.PrintSet(printed.printedAt(), printed.printedByName(), printed.count());
    }
}
