package com.stockflow.procurement.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of the receipt list; no lines. The names are for display; the ids stay for links. {@code receiptType}:
 * PRODUCTION (4A-5); {@code productionOrderId}, {@code productionOrderCode}: the production
 * order it is against.
 */
public record GoodsReceiptRowResponse(UUID id, String number, UUID warehouseId, String warehouseCode,
                                      String warehouseName, String status, String deliveryNote, Instant receivedAt,
                                      UUID receivedBy, String receivedByName, Instant confirmedAt, UUID confirmedBy,
                                      String confirmedByName, Instant closedAt, String receiptType,
                                      UUID productionOrderId, String productionOrderCode,
                                      @io.swagger.v3.oas.annotations.media.Schema(description = "#526: the cartons "
                                              + "labelled on it, voided ones left out")
                                      int cartons,
                                      @io.swagger.v3.oas.annotations.media.Schema(description = "The cartons the "
                                              + "production coordinator handed over with it, to be counted while it "
                                              + "is a DRAFT; 0 for a receipt started without a handover")
                                      int handedOverCartons,
                                      @io.swagger.v3.oas.annotations.media.Schema(description = "The workshop that "
                                              + "printed the goods")
                                      UUID workshopId, String workshopCode, String workshopName) {
}
