package com.stockflow.product.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.internal.controller.dto.CustomerSkuListItemResponse;
import com.stockflow.product.internal.controller.dto.CustomerSkuResponse;
import com.stockflow.product.internal.domain.CustomerSkuStatus;
import com.stockflow.product.internal.service.CustomerSkuCatalogue;
import com.stockflow.product.internal.service.CustomerSkuLifecycleService;
import com.stockflow.product.internal.service.CustomerSkuListing;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A customer's own SKUs for the back office (kltn-docs 12 §4.6 step 18): what a Sales Staff member looks up to put a
 * customer's printed goods on a quote, and the Production Coordinator to draw a production order up. Read with
 * {@code product-variants:READ}, as every other variant is; the SKUs are issued only by a design's approval, never by
 * hand. Handlers are public so the permission proxy advises them.
 *
 * <p>Deliberately not narrowed to "the Sales owning the customer" (SCRUM-716): 12 BR-03 lets every Sales Staff member,
 * the Sales Manager and the coordinator look any customer's own SKUs up, and the system has no Sales owning a customer
 * (kltn-docs 18). The customer never reaches this endpoint (no {@code product-variants:READ}); on the portal they see
 * only their own SKUs (01 BR-20).</p>
 *
 * <p>Blocking, unblocking and retiring are here too ({@code /{id}/blocking}, {@code /activation},
 * {@code /obsoletion}): a customer's SKU is its own table since V20270105000100, no longer a variant reached through
 * its product, and its id is unknown to {@code ProductVariantController}. The permissions are the ones the variant
 * moves take - UPDATE to take it off sale, APPROVE to put it back on sale or retire it.</p>
 */
@RestController
@RequestMapping("/api/v1/customer-skus")
@Tag(name = "Customer SKUs", description = "The SKUs issued to a customer for their approved designs")
class CustomerSkuController {

    private final CustomerSkuListing listing;
    private final CustomerSkuCatalogue catalogue;
    private final CustomerSkuLifecycleService lifecycle;

    CustomerSkuController(CustomerSkuListing listing, CustomerSkuCatalogue catalogue,
                          CustomerSkuLifecycleService lifecycle) {
        this.listing = listing;
        this.catalogue = catalogue;
        this.lifecycle = lifecycle;
    }

    /**
     * A customer's own SKUs, narrowed to a product and a catalogue variant when those are given: what the quote editor
     * reads. Every customer's SKUs of one product are {@code ProductCustomerSkuController}'s question, paged.
     */
    @GetMapping
    @Operation(summary = "A customer's own SKUs, of one product (and one catalogue variant) when given, each with the "
            + "pieces per carton, the VAT rate a quote line of it copies today and its owner's name and code")
    @RequiresPermission(resource = ProductResources.VARIANTS, action = Action.READ)
    public ApiResponse<List<CustomerSkuResponse>> list(@RequestParam UUID customerId,
                                                       @RequestParam(required = false) UUID productId,
                                                       @RequestParam(required = false) UUID variantId) {
        return ApiResponse.ok(listing.ownedBy(customerId, productId, variantId).stream()
                .map(CustomerSkuController::response).toList());
    }

    /**
     * Every customer's SKUs, a page at a time: the back office's own page of them. Beside {@link #list} rather than in
     * its place, whose callers (the quote editor) need one customer's SKUs whole.
     */
    @GetMapping("/listing")
    @Operation(summary = "Every customer's SKUs, paginated and filterable",
            description = "q matches the SKU, its name, its source variant's SKU and its product's name or code; "
                    + "product matches the product's name or code alone. createdFrom and createdTo are days in "
                    + "Asia/Ho_Chi_Minh, both included. sort: sku, name, status, createdAt, sourceSku or productName, "
                    + "with ,asc or ,desc (e.g. sku,desc); default createdAt,desc.")
    @RequiresPermission(resource = ProductResources.VARIANTS, action = Action.READ)
    public ApiResponse<PageResponse<CustomerSkuListItemResponse>> listing(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) Integer size,
            @RequestParam(name = "q", required = false) String search,
            @RequestParam(required = false) String sku,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) UUID productId,
            @RequestParam(required = false) String product,
            @RequestParam(required = false) String sourceSku,
            @RequestParam(required = false) List<CustomerSkuStatus> status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate createdFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate createdTo,
            @RequestParam(required = false) String sort) {
        var criteria = new CustomerSkuCatalogue.Search(search, sku, name, customerId, productId, product, sourceSku,
                status, createdFrom, createdTo);
        return ApiResponse.ok(catalogue.list(criteria, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size, sort)
                .map(CustomerSkuController::item));
    }

    @GetMapping("/{id}")
    @Operation(summary = "One customer SKU with its product and source variant, by its own id",
            description = "404 CUSTOMER_SKU_NOT_FOUND, a catalogue variant's id included.")
    @RequiresPermission(resource = ProductResources.VARIANTS, action = Action.READ)
    public ApiResponse<CustomerSkuListItemResponse> get(@PathVariable UUID id) {
        return ApiResponse.ok(catalogue.find(id).map(CustomerSkuController::item)
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_SKU_NOT_FOUND, "No customer SKU " + id)));
    }

    @PostMapping("/{id}/activation")
    @Operation(summary = "Put a blocked customer SKU on sale again (its product on sale, its variant active)",
            description = "404 CUSTOMER_SKU_NOT_FOUND; 409 INVALID_CUSTOMER_SKU_TRANSITION when it is not BLOCKED, "
                    + "or its product is not approved or published, or the variant it was drawn on is not ACTIVE.")
    @RequiresPermission(resource = ProductResources.VARIANTS, action = Action.APPROVE)
    public ApiResponse<CustomerSkuResponse> activate(@PathVariable UUID id) {
        return ApiResponse.ok(response(listing.one(lifecycle.activate(id))));
    }

    @PostMapping("/{id}/blocking")
    @Operation(summary = "Take a customer SKU off sale for now",
            description = "404 CUSTOMER_SKU_NOT_FOUND; 409 INVALID_CUSTOMER_SKU_TRANSITION unless it is ACTIVE.")
    @RequiresPermission(resource = ProductResources.VARIANTS, action = Action.UPDATE)
    public ApiResponse<CustomerSkuResponse> block(@PathVariable UUID id) {
        return ApiResponse.ok(response(listing.one(lifecycle.block(id))));
    }

    @PostMapping("/{id}/obsoletion")
    @Operation(summary = "Retire a customer SKU for good",
            description = "404 CUSTOMER_SKU_NOT_FOUND; 409 INVALID_CUSTOMER_SKU_TRANSITION when it is OBSOLETE already.")
    @RequiresPermission(resource = ProductResources.VARIANTS, action = Action.APPROVE)
    public ApiResponse<CustomerSkuResponse> obsolete(@PathVariable UUID id) {
        return ApiResponse.ok(response(listing.one(lifecycle.obsolete(id))));
    }

    private static CustomerSkuListItemResponse item(CustomerSkuCatalogue.Row row) {
        ProductSummary product = row.product();
        return new CustomerSkuListItemResponse(response(row.listed()), row.createdAt(), row.obsoletedAt(),
                product == null ? null : product.code(), product == null ? null : product.name(),
                product == null ? null : product.status().name(),
                row.sourceStatus() == null ? null : row.sourceStatus().name());
    }

    static CustomerSkuResponse response(CustomerSkuListing.Listed listed) {
        return new CustomerSkuResponse(listed.sku().id(), listed.sku().productId(), listed.sku().sku(),
                listed.sku().name(), listed.sku().ownerCustomerId(), listed.sku().designSnapshotId(),
                listed.sku().sourceVariantId(), listed.sku().sourceSku(), listed.sku().status(),
                listed.unitsPerCarton(), listed.taxClass(), listed.taxRate(), listed.ownerName(),
                listed.ownerCode(), listed.print() == null ? null
                        : new CustomerSkuResponse.Print(listed.print().methodCode(), listed.print().methodName(),
                        listed.print().layout(), listed.print().colourCount(), listed.print().plateCount()));
    }
}
