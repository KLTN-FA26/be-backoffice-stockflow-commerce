package com.stockflow.product.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.product.internal.controller.dto.PrintMaterialRequest;
import com.stockflow.product.internal.controller.dto.PrintMaterialResponse;
import com.stockflow.product.internal.controller.dto.PrintVersionRequest;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintMaterialTone;
import com.stockflow.product.internal.domain.PrintRules;
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.service.PrintMaterialService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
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
 * Print materials (product owner, 2026-12-20), under {@code product-print-methods} like the print product types. A
 * material is never deleted, and its code and shape never change. Handlers are public so the permission proxy is
 * certain to advise them.
 */
@RestController
@RequestMapping("/api/v1/print-materials")
@Tag(name = "Print materials", description = "The materials a model's print meshes name and a print product type takes")
class PrintMaterialController {

    private final PrintMaterialService materials;
    private final PrintRuleWebMapper mapper;

    PrintMaterialController(PrintMaterialService materials, PrintRuleWebMapper mapper) {
        this.materials = materials;
        this.mapper = mapper;
    }

    @GetMapping
    @Operation(summary = "The print materials with what uses them, by sort order then code")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<List<PrintMaterialResponse>> list(@RequestParam(required = false) String status) {
        PrintConfigStatus filter = PrintRuleWebMapper.parse(PrintConfigStatus.class, status, "status");
        return ApiResponse.ok(materials.list(filter).stream().map(mapper::toResponse).toList());
    }

    @GetMapping("/{id}")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<PrintMaterialResponse> get(@PathVariable UUID id) {
        return ApiResponse.ok(mapper.toResponse(materials.get(id)));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create an ACTIVE print material", description = "409 PRINT_MATERIAL_CODE_TAKEN / _NAME_TAKEN.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.CREATE)
    public ApiResponse<PrintMaterialResponse> create(@RequestBody PrintMaterialRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(materials.create(request.code(),
                PrintRuleWebMapper.parse(PrintShape.class, request.shape(), "shape"), request.name(),
                PrintRuleWebMapper.parse(PrintMaterialTone.class, request.tone(), "tone"), request.customerNote(),
                request.sortOrder(), request.note(), user.userId())));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Change a material's name, base, customer note or sort order; code and shape never change",
            description = "Every field left out keeps the stored value; a new tone needs note. 409 OPTIMISTIC_LOCK "
                    + "when the material changed since version.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintMaterialResponse> update(@PathVariable UUID id, @RequestBody PrintMaterialRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        if (request.version() == null) {
            throw PrintRules.invalid("version", "NotNull", "The version read is required");
        }
        return ApiResponse.ok(mapper.toResponse(materials.update(id, request.version(), request.name(),
                PrintRuleWebMapper.parse(PrintMaterialTone.class, request.tone(), "tone"), request.customerNote(),
                request.sortOrder(), request.note(), user.userId())));
    }

    @PostMapping("/{id}/activation")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintMaterialResponse> activate(@PathVariable UUID id,
                                                       @Valid @RequestBody PrintVersionRequest request,
                                                       @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(materials.activate(id, request.version(), request.note(),
                user.userId())));
    }

    @PostMapping("/{id}/deactivation")
    @Operation(summary = "No new model and no type newly takes it; what already uses it keeps working")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintMaterialResponse> deactivate(@PathVariable UUID id,
                                                         @Valid @RequestBody PrintVersionRequest request,
                                                         @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(materials.deactivate(id, request.version(), request.note(),
                user.userId())));
    }
}
