package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * Estimate how a source loads before it is packed (SCRUM-287 PR EST; advisory, LP2-1).
 *
 * @param sources        exactly one for now: {@code {type: ORDER, id}}, and the delivery batch when one is estimated
 * @param warehouseId    optional, and never a choice: the estimate is of the order's own shipping warehouse - the one
 *                       it was released to, or the one Sales chose while it is CONFIRMED (09 §4.0 step 1, RTM-ESTWH).
 *                       An order with none chosen yet is refused (409 LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN) whatever
 *                       is sent here; a value other than the order's is refused (400 WarehouseMismatch)
 * @param vehicleTypeIds the vehicle types the plan may use; empty or absent: every active type
 * @param selectionMode  SINGLE_TYPE ("Một loại", the default), FEWEST_VEHICLES ("Ít xe nhất"), KEEP_LINES ("Giữ
 *                       nguyên dòng"), PRIORITY_FILL ("Ưu tiên + hàng chèn") or OVER_CAPACITY ("Vượt sức chứa");
 *                       WF4-LP-MODES
 * @param fillOrderLineIds the order lines that are filler cargo ("hàng chèn"), PRIORITY_FILL only (RTM-LPGROUP);
 *                       absent: every line main cargo
 */
public record LoadEstimateRequest(@NotEmpty @Size(max = 1) List<@Valid @NotNull SourceRef> sources,
                                  UUID warehouseId,
                                  @Size(max = 20) List<@NotNull UUID> vehicleTypeIds,
                                  @Pattern(regexp = "SINGLE_TYPE|FEWEST_VEHICLES|KEEP_LINES|PRIORITY_FILL|OVER_CAPACITY")
                                  String selectionMode,
                                  @Size(max = 500) List<@NotNull UUID> fillOrderLineIds) {

    /**
     * @param deliveryBatchId optional: one delivery batch of the order (HOP-DONG-API-2 LE1) - of its signed schedule
     *                        (404 DELIVERY_BATCH_NOT_FOUND), with nothing handed over and not closed (409
     *                        LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE); absent: the whole order
     */
    public record SourceRef(@NotNull @Pattern(regexp = "ORDER") String type, @NotNull UUID id, UUID deliveryBatchId) {

        /** The whole order. */
        public SourceRef(String type, UUID id) {
            this(type, id, null);
        }
    }
}
