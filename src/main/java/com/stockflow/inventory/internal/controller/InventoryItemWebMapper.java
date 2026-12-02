package com.stockflow.inventory.internal.controller;

import com.stockflow.inventory.api.ItemLogistics;
import com.stockflow.inventory.internal.controller.dto.InventoryItemResponse;
import com.stockflow.inventory.internal.controller.dto.InventoryItemSummaryResponse;
import com.stockflow.inventory.internal.controller.dto.UpdateItemLogisticsRequest;
import com.stockflow.inventory.internal.service.InventoryItems;
import org.springframework.stereotype.Component;

@Component
class InventoryItemWebMapper {

    InventoryItemResponse toResponse(InventoryItems.Detail d) {
        var l = d.logistics();
        var n = d.names();
        return new InventoryItemResponse(d.id(), d.sku(), d.version(),
                new InventoryItemResponse.Logistics(l.unitOfMeasure(), l.barcode()),
                n == null ? null : n.productId(), n == null ? null : n.productName(),
                n == null ? null : n.variantName(), n == null ? null : n.customerSkuId(),
                n == null ? null : n.ownerCustomerId(), n == null ? null : n.ownerCustomerName(),
                n == null ? null : n.ownerCustomerCode());
    }

    InventoryItemSummaryResponse toSummary(InventoryItems.Summary s) {
        var n = s.names();
        var k = s.stock();
        return new InventoryItemSummaryResponse(s.id(), s.sku(), s.unitOfMeasure(), s.barcode(),
                n == null ? null : n.productId(), n == null ? null : n.productName(),
                n == null ? null : n.variantName(), n == null ? null : n.status(),
                n == null ? null : n.customerSkuId(), n == null ? null : n.ownerCustomerId(),
                n == null ? null : n.ownerCustomerName(), n == null ? null : n.ownerCustomerCode(),
                k == null ? null : k.onHand(), k == null ? null : k.available(),
                k == null ? null : k.reserved(), k == null ? null : k.allocated(), k == null ? null : k.atp(),
                k == null ? null : k.onHandCartons(), k == null ? null : k.availableCartons(),
                k == null ? null : k.atpCartons(), k == null ? null : k.byStatus(),
                k == null ? null : k.warehouses().stream().map(w -> new InventoryItemSummaryResponse.Warehouse(
                        w.code(), w.name(), w.onHand(), w.atp())).toList(),
                k == null ? null : k.lotCount(), k == null ? null : k.oldestLotReceivedAt(),
                k == null ? null : k.lastMovementAt(), k == null ? null : k.lastOutboundAt());
    }

    ItemLogistics toLogistics(UpdateItemLogisticsRequest r) {
        return new ItemLogistics(r.unitOfMeasure(), r.barcode());

    }
}
