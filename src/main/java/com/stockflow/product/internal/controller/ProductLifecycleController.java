package com.stockflow.product.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.internal.controller.dto.DiscontinueProductRequest;
import com.stockflow.product.internal.controller.dto.ProductDiscontinuationResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * A product's end of life (SCRUM-461): discontinue (→ {@code DISCONTINUED}, terminal), from DRAFT, PUBLISHED or
 * UNPUBLISHED. Same URL as before, under {@code /api/v1/products}.
 *
 * <p><b>Who.</b> kltn-docs 01 §5 (chốt lại 2026-12-04, vòng đời mới): every transition of a product - publishing,
 * unpublishing, discontinuing - is the Sales Manager's and the System Admin's. It is {@code product-products:APPROVE},
 * the sign-off class of action that publishing holds too; the resource {@code product-lifecycle} that kept
 * discontinuing for the System Admin alone was retired by V20270316000100, and suspension and resumption went with
 * the {@code INACTIVE} status (unpublishing replaces them, {@code CatalogManagementController}).</p>
 */
@RestController
@RequestMapping("/api/v1/products")
@Tag(name = "Products", description = "Product master data")
class ProductLifecycleController {

    private final ProductService productService;
    private final ProductResponses responses;

    ProductLifecycleController(ProductService productService, ProductResponses responses) {
        this.productService = productService;
        this.responses = responses;
    }

    /**
     * Terminal (WBS 3.1.8.1). BR-PRD-005 is a warning (kltn-docs 01 step 12): the product is discontinued
     * and the response lists the production order lines and order lines that still refer to it. The body
     * carries the reason (mandatory) and the version the screen read.
     */
    @PostMapping("/{productId}/discontinuation")
    @Operation(summary = "Discontinue a draft, published or unpublished product, with a reason; "
            + "open production orders and orders are reported as warnings, never refused")
    @RequiresPermission(resource = ProductResources.PRODUCTS, action = Action.APPROVE)
    public ApiResponse<ProductDiscontinuationResponse> discontinue(@PathVariable UUID productId,
                                                                   @Valid @RequestBody DiscontinueProductRequest request) {
        return ApiResponse.ok(responses.toResponse(
                productService.discontinue(productId, request.reason(), request.version())));
    }
}
