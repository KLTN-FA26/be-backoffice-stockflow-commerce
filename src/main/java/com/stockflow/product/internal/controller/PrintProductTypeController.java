package com.stockflow.product.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.product.internal.controller.dto.PrintProductTypeRequest;
import com.stockflow.product.internal.controller.dto.PrintProductTypeResponse;
import com.stockflow.product.internal.controller.dto.PrintTypeMemberResponse;
import com.stockflow.product.internal.controller.dto.PrintVariantTypeRequest;
import com.stockflow.product.internal.controller.dto.PrintVariantTypeResponse;
import com.stockflow.product.internal.controller.dto.PrintVersionRequest;
import com.stockflow.product.internal.controller.dto.UnmatchedPrintTemplateResponse;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintRules;
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.service.PrintProductTypeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Print product types and the variants put in one by hand (design-3d-print plan §3.2, §3.5), under
 * {@code product-print-methods} (declared on {@link PrintMethodController}). A type is never deleted, and its code and
 * shape never change. Handlers are public so the permission proxy is certain to advise them.
 */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "Print product types", description = "Product types of the print matrix and manual assignments")
class PrintProductTypeController {

    private final PrintProductTypeService types;
    private final PrintRuleWebMapper mapper;

    PrintProductTypeController(PrintProductTypeService types, PrintRuleWebMapper mapper) {
        this.types = types;
        this.mapper = mapper;
    }

    @GetMapping("/print-product-types")
    @Operation(summary = "The print product types with their variant counts, by sort order then code")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<List<PrintProductTypeResponse>> list(@RequestParam(required = false) String status) {
        PrintConfigStatus filter = PrintRuleWebMapper.parse(PrintConfigStatus.class, status, "status");
        return ApiResponse.ok(types.list(filter).stream().map(mapper::toResponse).toList());
    }

    @GetMapping("/print-product-types/unmatched")
    @Operation(summary = "Templates that belong to no ACTIVE print product type",
            description = "They offer only what a variant exception switches on; problem says why.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<List<UnmatchedPrintTemplateResponse>> unmatched() {
        return ApiResponse.ok(types.unmatched().stream().map(mapper::toResponse).toList());
    }

    @GetMapping("/print-product-types/{id}")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<PrintProductTypeResponse> get(@PathVariable UUID id) {
        return ApiResponse.ok(mapper.toResponse(types.get(id)));
    }

    @GetMapping("/print-product-types/{id}/variants")
    @Operation(summary = "The variants that belong to the type now, by hand or by the automatic match, by SKU")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<List<PrintTypeMemberResponse>> variants(@PathVariable UUID id) {
        return ApiResponse.ok(types.members(id).stream().map(mapper::toResponse).toList());
    }

    @PostMapping("/print-product-types")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create an ACTIVE print product type",
            description = "409 PRINT_PRODUCT_TYPE_CODE_TAKEN / _NAME_TAKEN; a material another ACTIVE type of the "
                    + "shape takes is 409 PRINT_PRODUCT_TYPE_MATERIAL_TAKEN naming materials[i].")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.CREATE)
    public ApiResponse<PrintProductTypeResponse> create(@RequestBody PrintProductTypeRequest request,
                                                        @AuthenticatedUser CurrentUser user) {
        if (request.code() == null || request.code().isBlank()) {
            throw PrintRules.invalid("code", "NotBlank", "The code is required");
        }
        return ApiResponse.ok(mapper.toResponse(types.create(request.code(),
                PrintRuleWebMapper.parse(PrintShape.class, request.shape(), "shape"), request.name(),
                request.sortOrder(), request.materials(), request.note(), user.userId())));
    }

    @PutMapping("/print-product-types/{id}")
    @Operation(summary = "Change a type's name, sort order or materials; code and shape never change",
            description = "Every field left out keeps the stored value; code and shape are ignored. 409 "
                    + "OPTIMISTIC_LOCK when the type changed since version.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintProductTypeResponse> update(@PathVariable UUID id,
                                                        @RequestBody PrintProductTypeRequest request,
                                                        @AuthenticatedUser CurrentUser user) {
        if (request.version() == null) {
            throw PrintRules.invalid("version", "NotNull", "The version read is required");
        }
        return ApiResponse.ok(mapper.toResponse(types.update(id, request.version(), request.name(),
                request.sortOrder(), request.materials(), request.note(), user.userId())));
    }

    @PostMapping("/print-product-types/{id}/activation")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintProductTypeResponse> activate(@PathVariable UUID id,
                                                          @Valid @RequestBody PrintVersionRequest request,
                                                          @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(types.activate(id, request.version(), request.note(),
                user.userId())));
    }

    @PostMapping("/print-product-types/{id}/deactivation")
    @Operation(summary = "No longer matched and giving no option, even to variants put in it by hand")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintProductTypeResponse> deactivate(@PathVariable UUID id,
                                                            @Valid @RequestBody PrintVersionRequest request,
                                                            @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(types.deactivate(id, request.version(), request.note(),
                user.userId())));
    }

    @GetMapping("/print-variant-types/{variantId}")
    @Operation(summary = "The type the variant was put in by hand; data null when it follows the automatic match")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<PrintVariantTypeResponse> variantType(@PathVariable UUID variantId) {
        return ApiResponse.ok(types.variantType(variantId).map(mapper::toResponse).orElse(null));
    }

    @PutMapping("/print-variant-types/{variantId}")
    @Operation(summary = "Put the variant in a type by hand, or move it",
            description = "The type must be ACTIVE (409 PRINT_PRODUCT_TYPE_INACTIVE) and of the shape of every "
                    + "template model of the variant (400 PRINT_RULE_INVALID). version: the manual choice read, left "
                    + "out when there was none; else 409 OPTIMISTIC_LOCK.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintVariantTypeResponse> chooseType(@PathVariable UUID variantId,
                                                            @Valid @RequestBody PrintVariantTypeRequest request,
                                                            @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(types.chooseType(variantId, request.printProductTypeId(),
                request.version(), request.note(), user.userId())));
    }

    @DeleteMapping("/print-variant-types/{variantId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Back to the automatic match", description = "404 PRINT_VARIANT_TYPE_NOT_FOUND; 409 "
            + "OPTIMISTIC_LOCK when the choice changed since version.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public void automatic(@PathVariable UUID variantId, @RequestParam long version,
                          @RequestParam(required = false) String note, @AuthenticatedUser CurrentUser user) {
        types.automatic(variantId, version, note, user.userId());
    }
}
