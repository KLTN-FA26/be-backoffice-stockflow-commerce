package com.stockflow.inventory.internal.controller;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.internal.controller.dto.StockPackageListRequest;
import com.stockflow.inventory.internal.service.StockPackageLabel;
import com.stockflow.inventory.internal.service.StockPackageListPdfRenderer;
import com.stockflow.inventory.internal.service.StockPackageLists;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * The LPN list: an A4 paper with one scannable row per carton (QR code and Code 128 barcode of the LPN), for scanning
 * cartons whose labels cannot be reached - a demonstration away from a real warehouse, a pallet turned the wrong way.
 * Its own endpoint, beside the carton labels of {@link StockPackageController}: a label is stuck on a carton, this is a
 * paper about many. Printing is {@code inventory-stock-packages:CREATE}, as for labels.
 *
 * <p>Like labels, it answers a binary on success and the JSON envelope on error.</p>
 */
@RestController
@Tag(name = "Stock packages", description = "Carton lookup, and LPN labels for cartons as a PDF to print")
@RequestMapping("/api/v1/inventory/stock-packages")
class StockPackageListController {

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm");

    private final StockPackageLists lists;
    private final StockPackageListPdfRenderer renderer;
    private final IdentityService identities;
    private final Clock clock;

    StockPackageListController(StockPackageLists lists, StockPackageListPdfRenderer renderer,
                               IdentityService identities, Clock clock) {
        this.lists = lists;
        this.renderer = renderer;
        this.identities = identities;
        this.clock = clock;
    }

    /**
     * Two steps on purpose, as for labels: the cartons are chosen in read-only transactions that end before the
     * renderer starts, so no database connection is held while up to 500 rows are drawn.
     */
    @PostMapping(value = "/lpn-list", produces = MediaType.APPLICATION_PDF_VALUE)
    @Operation(summary = "Print an LPN list as a PDF",
            description = "An A4 paper, the StockFlowCommerce letterhead with the company's address and contacts, then "
                    + "one row per carton in LPN order: the LPN as a QR code, as text and as a Code 128 barcode, the "
                    + "SKU and item name, the lot, the count per carton and a box to tick once scanned; a total and "
                    + "three signatures at the end. Send Accept: application/pdf, application/json - errors are the "
                    + "usual JSON envelope: 400 VALIDATION_FAILED for both selectors, 403 for a location or carton "
                    + "outside the caller's warehouses, 404 LOCATION_NOT_FOUND and STOCK_PACKAGE_NOT_FOUND, 409 "
                    + "INVALID_STOCK_PACKAGE_TRANSITION for a closed carton named by LPN, 422 "
                    + "STOCK_PACKAGE_LABELS_EMPTY (nothing chosen, or no live carton at the location) and "
                    + "STOCK_PACKAGE_LABELS_TOO_MANY (over 500 cartons).")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "The list",
            content = @Content(mediaType = MediaType.APPLICATION_PDF_VALUE,
                    schema = @Schema(type = "string", format = "binary")))
    @RequiresPermission(resource = InventoryResources.STOCK_PACKAGES, action = Action.CREATE)
    public ResponseEntity<byte[]> lpnList(@Valid @RequestBody StockPackageListRequest request,
                                          @AuthenticatedUser CurrentUser actor) {
        List<StockPackageLabel> cartons = lists.listFor(request.location(), request.lpns());
        String printedBy = identities.displayNames(List.of(actor.userId()))
                .getOrDefault(actor.userId(), actor.username());
        byte[] pdf = renderer.render(cartons, StockPackageLists.normalLocation(request.location()), printedBy);
        String fileName = "lpn-list-%s.pdf".formatted(FILE_TIME.format(clock.instant().atZone(BusinessCalendar.ZONE)));
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(fileName).build()
                        .toString())
                .body(pdf);
    }
}
