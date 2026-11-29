package com.stockflow.fulfillment.internal.controller;

import com.stockflow.fulfillment.internal.controller.dto.LoadEstimateOrderState;
import com.stockflow.fulfillment.internal.controller.dto.LoadEstimateRequest;
import com.stockflow.fulfillment.internal.controller.dto.LoadEstimateResponse;
import com.stockflow.fulfillment.internal.controller.dto.TrialLoadEstimateRequest;
import com.stockflow.fulfillment.internal.controller.dto.TrialLoadEstimateResponse;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;
import com.stockflow.fulfillment.internal.service.LoadEstimates;
import org.springframework.stereotype.Component;

import java.util.List;

/** Load estimates to and from their wire format (SCRUM-287 PR EST). */
@Component
class LoadEstimateWebMapper {

    LoadEstimates.CreateEstimate toCommand(LoadEstimateRequest r) {
        List<LoadEstimates.Source> sources = r.sources().stream()
                .map(s -> new LoadEstimates.Source(LoadEstimates.SourceType.valueOf(s.type()), s.id(),
                        s.deliveryBatchId())).toList();
        return new LoadEstimates.CreateEstimate(sources, r.warehouseId(), r.vehicleTypeIds() == null ? List.of() : r.vehicleTypeIds(),
                r.selectionMode() == null ? null : SelectionMode.valueOf(r.selectionMode()), r.fillOrderLineIds());
    }

    LoadEstimateResponse toResponse(LoadEstimates.LoadEstimateView v) {
        return new LoadEstimateResponse(v.id(), v.sourceType().name(), v.sourceId(), v.warehouseId(), v.status(),
                v.selectionMode().name(), v.vehicleTypeIds(), v.lines(), v.missing(), v.incomplete(), v.warnings(), v.vehicles(),
                v.unplaced(), v.meta(), v.createdAt(), v.createdBy(), v.deliveryBatchId(), v.deliveryBatchSeq());
    }

    LoadEstimateOrderState toResponse(LoadEstimates.OrderEstimateState s) {
        LoadEstimates.StaleEstimate stale = s.stale();
        return new LoadEstimateOrderState(s.orderId(), s.shippingWarehouseId(),
                s.current() == null ? null : toResponse(s.current()),
                stale == null ? null : new LoadEstimateOrderState.StaleEstimate(stale.estimateId(), stale.warehouseId(),
                        stale.warehouseCode(), stale.warehouseName(), stale.createdAt(), stale.createdBy()));
    }

    LoadEstimates.TrialEstimate toCommand(TrialLoadEstimateRequest r) {
        List<LoadEstimates.TrialLine> lines = r.lines().stream()
                .map(l -> new LoadEstimates.TrialLine(l.name(), l.group(), l.lengthMm(), l.widthMm(), l.heightMm(),
                        l.quantity(), l.totalWeightKg(), l.rotatable() == null || l.rotatable(),
                        Boolean.TRUE.equals(l.fill())))
                .toList();
        return new LoadEstimates.TrialEstimate(lines, r.vehicleTypeIds() == null ? List.of() : r.vehicleTypeIds(),
                r.selectionMode() == null ? null : SelectionMode.valueOf(r.selectionMode()));
    }

    TrialLoadEstimateResponse toResponse(LoadEstimates.TrialView v) {
        return new TrialLoadEstimateResponse(true, v.selectionMode().name(), v.vehicleTypeIds(), v.vehicles(),
                v.unplaced(), v.meta());
    }
}
