package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDate;

/**
 * "Khuôn lưu đến dd/mm/yyyy" for the customer (LUONG-NGHIEP-VU 4.4; B3.4): a day, never a cost.
 *
 * @param sku       the customer's own SKU asked about
 * @param keepUntil the last day its plates are kept; after it a remake is charged to the customer (4.3, 4.5). May be
 *                  in the past: the plates were kept until then
 */
@Schema(description = "Until when the plates of the customer's own SKU are kept; no cost")
public record PlateKeepResponse(String sku, LocalDate keepUntil) {
}
