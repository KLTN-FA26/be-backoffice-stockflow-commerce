package com.stockflow.order.internal.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/**
 * What a new quote request would hold if it asked again for one of the customer's orders ("Đặt lại"). Read only: the
 * storefront sends each project's requestable lines through {@code POST /design-projects/{projectId}/quote-request-lines}
 * ({@code designId}, {@code cartons}), with {@code deliveryAddressId} and {@code desiredBatchCount}.
 */
@Schema(name = "ReorderDraft")
public record ReorderDraftResponse(
        UUID orderId,
        @Schema(description = "The delivery address the order was priced for (an address-book id), or null: the "
                + "request then takes the customer's default delivery address", nullable = true)
        UUID deliveryAddressId,
        @Schema(description = "How many delivery batches the order had, 1 to 20") int desiredBatchCount,
        @Schema(description = "One group per design project: a quote request asks for one project's designs")
        List<Project> projects,
        @Schema(description = "Lines with no design project (an ordinary SKU, or a design no longer found): shown, "
                + "never requestable")
        List<Line> withoutProject) {

    public record Project(UUID projectId, String projectName,
                          @Schema(description = "ACTIVE or ARCHIVED (a closed project still takes approved designs)")
                          String projectStatus,
                          List<Line> lines) { }

    public record Line(String sku, String designName, UUID designId, UUID designSnapshotId,
                       @Schema(description = "Cartons of the old order, two lines of one design added") int cartons,
                       @Schema(description = "Units per carton of the old order, for display only: a quote request "
                               + "asks by the carton", nullable = true) Integer unitsPerCarton,
                       @Schema(description = "Whether this line may be asked for again") boolean requestable,
                       @Schema(description = "Why not, when requestable is false: NO_DESIGN, SKU_NOT_ACTIVE, "
                               + "PRODUCT_NOT_AVAILABLE, DESIGN_NOT_APPROVED", nullable = true) String blockedReason,
                       @Schema(description = "The catalogue's answer for the SKU (PURCHASABLE, PRODUCT_NOT_PUBLISHED, "
                               + "PRODUCT_DISCONTINUED, VARIANT_NOT_PUBLISHED, SKU_NOT_ACTIVE)", nullable = true)
                       String purchasability) { }
}
