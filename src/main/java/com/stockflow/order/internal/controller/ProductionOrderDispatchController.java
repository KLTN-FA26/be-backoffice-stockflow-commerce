package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.design.api.DesignPrint;
import com.stockflow.order.internal.service.ProductionOrderDispatch;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What a production order is printed by (17 §4.3 step 7): the slip it was sent with and the dossier of each line - read
 * under {@code production-dispatch:READ} (V20270130000100): the Production Coordinator, the Sales Manager and the
 * warehouse manager, those coming to their warehouses. Not Sales, who read production orders.
 *
 * <p>Handler methods are public, as on {@link ProductionOrderController}: the permission aspect needs a proxied public
 * method.</p>
 */
@RestController
@RequestMapping("/api/v1/production-orders/{id}")
@Tag(name = "Production orders")
class ProductionOrderDispatchController {

    /** What a line's design is printed with, as approved. */
    @Schema(name = "ProductionOrderDossierPrint")
    record DossierPrintResponse(String methodCode, String methodName,
                                @Schema(description = "ONE_SIDE, TWO_SIDES or FULL_WRAP") String layout,
                                @Schema(description = "The colours the Production Coordinator confirmed at approval")
                                int colourCount,
                                @Schema(description = "Plates or screens, white and underbase included") int plateCount,
                                @Schema(description = "Why it was approved over the method's colour limit; null within "
                                        + "it") String overLimitReason,
                                @Schema(description = "The inks of the approved layout; empty for a layout that "
                                        + "declares none") List<InkResponse> inks,
                                @Schema(description = "The kind of product the design is on, which decides the faces "
                                        + "a layout prints; null when the design's snapshot has no template",
                                        example = "parametric-box") String modelKind) {
    }

    /** One ink of the approved layout. */
    @Schema(name = "ProductionOrderDossierInk")
    record InkResponse(String hex, String name, String ref, boolean white, boolean spot, boolean special) {
    }

    /** One file of the dossier, with a link of minutes. */
    @Schema(name = "ProductionOrderDossierFile")
    record DossierFileResponse(@Schema(description = "SLIP, PRINT_READY, TECHNICAL_SPEC, PRODUCTION_INSTRUCTION, "
            + "CUSTOMER_PREVIEW, ORIGINAL_IMAGE or SOURCE_FILE") String kind, String name, String contentType,
                               long sizeBytes, @Schema(description = "SHA-256, checked against the store before the "
            + "link was issued") String checksum, String url, Instant expiresAt) {
    }

    /** Everything one line is printed by, each file only when it exists. */
    @Schema(name = "ProductionOrderDossier")
    record DossierResponse(UUID productionOrderId, String productionOrderCode, UUID lineId, String sku,
                           UUID designSnapshotId, String printFileChecksum,
                           @Schema(description = "Null when the design's print could not be read")
                           DossierPrintResponse print, List<DossierFileResponse> files,
                           @Schema(description = "Who confirmed holding the rights to the design's images and when, "
                                   + "from the review round that approved it; null for a design approved before "
                                   + "submissions recorded the commitment")
                           ImageRightsResponse imageRights,
                           @Schema(description = "Files the dossier should hold but the object store no longer does: "
                                   + "left out of files, never a server fault (503 is only a store that cannot be "
                                   + "reached). Empty when nothing is missing")
                           List<MissingFileResponse> missing) {
    }

    /** A file left out of the dossier because the store no longer holds it. */
    @Schema(name = "ProductionOrderDossierMissingFile")
    record MissingFileResponse(@Schema(description = "SLIP, PRINT_READY, TECHNICAL_SPEC, PRODUCTION_INSTRUCTION, "
            + "CUSTOMER_PREVIEW, ORIGINAL_IMAGE or SOURCE_FILE") String kind,
                               @Schema(description = "The file's name when known without the file: the slip's, an "
                                       + "image's or a source file's; null for a file of the approved bundle")
                               String name,
                               @Schema(description = "NOT_IN_STORAGE: the store holds no object under its key")
                               String reason) {
    }

    record ImageRightsResponse(@Schema(example = "IMAGE-RIGHTS/1") String terms, UUID confirmedBy,
                               @Schema(description = "Null when the account is gone") String confirmedByName,
                               Instant confirmedAt) {
    }

    private final ProductionOrderDispatch dispatch;

    ProductionOrderDispatchController(ProductionOrderDispatch dispatch) {
        this.dispatch = dispatch;
    }

    @GetMapping("/slip")
    @Operation(summary = "A link of minutes to the slip (PDF) the production order was sent with, after checking the "
            + "stored file is still the one sent. 404 PRODUCTION_ORDER_SLIP_NOT_FOUND, 409 PRODUCTION_ORDER_SLIP_MISMATCH")
    @RequiresPermission(resource = OrderResources.PRODUCTION_DISPATCH, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<DownloadLink> slip(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(dispatch.slipLink(id));
    }

    @GetMapping("/lines/{lineId}/dossier")
    @Operation(summary = "The whole dossier of one line (task 3.4): the slip once sent, every file of the approved "
            + "design - print file, production instruction, technical spec, preview - its original images and source "
            + "files, each only when it exists, as links of minutes issued after checking each file against what was "
            + "approved; and what the design is printed with. A manifest of links, not an archive. A file the store no "
            + "longer holds is left out and named in missing[] (kind, name, reason NOT_IN_STORAGE). 404 "
            + "PRODUCTION_ORDER_NOT_FOUND, 409 PRINT_FILE_MISMATCH or PRODUCTION_ORDER_SLIP_MISMATCH, 503 "
            + "STORAGE_ERROR only when the store cannot be reached")
    @RequiresPermission(resource = OrderResources.PRODUCTION_DISPATCH, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<DossierResponse> dossier(@PathVariable UUID id, @PathVariable UUID lineId,
                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        ProductionOrderDispatch.Dossier dossier = dispatch.dossier(id, lineId);
        DesignPrint print = dossier.print();
        return ApiResponse.ok(new DossierResponse(dossier.productionOrderId(), dossier.productionOrderCode(),
                dossier.lineId(), dossier.sku(), dossier.designSnapshotId(), dossier.printFileChecksum(),
                print == null ? null : new DossierPrintResponse(print.methodCode(), print.methodName(), print.layout(),
                        print.colourCount(), print.plateCount(), print.overLimitReason(), print.inks().stream()
                        .map(ink -> new InkResponse(ink.hex(), ink.name(), ink.ref(), ink.white(), ink.spot(),
                                ink.special())).toList(), print.modelKind()),
                dossier.files().stream().map(file -> new DossierFileResponse(file.kind().name(), file.name(),
                        file.contentType(), file.sizeBytes(), file.checksum(), file.url(), file.expiresAt())).toList(),
                dossier.imageRights() == null ? null : new ImageRightsResponse(dossier.imageRights().terms(),
                        dossier.imageRights().confirmedBy(), dossier.imageRights().confirmedByName(),
                        dossier.imageRights().confirmedAt()),
                dossier.missing().stream().map(gone -> new MissingFileResponse(gone.kind().name(), gone.name(),
                        gone.reason())).toList()));
    }
}
