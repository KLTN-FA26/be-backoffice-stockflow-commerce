package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.order.internal.controller.dto.PlateKeepResponse;
import com.stockflow.order.internal.service.CustomerPlateKeep;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The storefront's "Khuôn lưu đến dd/mm/yyyy" on the customer's SKU page and reorder screen (LUONG-NGHIEP-VU 4.4, 6;
 * THIET-KE k.8; B3.4).
 *
 * <p>Guarded as the customer's other reads of their own SKUs: {@code catalog-storefront:READ}, scope OWN, held by the
 * CUSTOMER role (the stock indicator, {@code GET /catalog/products/availability}). The customer is taken from the
 * token; a SKU that is not theirs answers 404 as one that does not exist, and a back-office reader 403. The answer is a
 * day, never a cost.</p>
 */
@RestController
@RequestMapping("/api/v1/customer-skus")
@Tag(name = "Customer SKUs")
class CustomerPlateKeepController {

    /** The customer's reads of their own SKUs ({@code CatalogController.STOREFRONT}). */
    static final String STOREFRONT = "catalog-storefront";

    private final CustomerPlateKeep plateKeep;

    CustomerPlateKeepController(CustomerPlateKeep plateKeep) {
        this.plateKeep = plateKeep;
    }

    @GetMapping("/me/{sku}/plate-keep")
    @Operation(summary = "Portal: until when the plates of my own SKU are kept - a remake after that day is charged "
            + "to me. 204 when there is no day to show (plates made for every run, not made yet, retired, worn, or "
            + "kept without a time limit); 404 CUSTOMER_SKU_NOT_FOUND for a SKU that is not mine; 403 for staff")
    @RequiresPermission(resource = STOREFRONT, action = Action.READ, scope = DataScope.OWN)
    public ResponseEntity<ApiResponse<PlateKeepResponse>> plateKeep(@PathVariable String sku,
                                                                    @AuthenticatedUser CurrentUser user) {
        return plateKeep.keepUntil(user, sku)
                .map(day -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(ApiResponse.ok(new PlateKeepResponse(sku, day))))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }
}
