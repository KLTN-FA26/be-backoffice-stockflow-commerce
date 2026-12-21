package com.stockflow.product.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.product.internal.controller.dto.EffectivePrintRulesResponse;
import com.stockflow.product.internal.controller.dto.PrintMethodImpactResponse;
import com.stockflow.product.internal.controller.dto.PrintMethodRequest;
import com.stockflow.product.internal.controller.dto.PrintMethodResponse;
import com.stockflow.product.internal.controller.dto.PrintRuleChangeResponse;
import com.stockflow.product.internal.controller.dto.PrintVersionRequest;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintRuleTier;
import com.stockflow.product.internal.domain.PrintRules;
import com.stockflow.product.internal.service.PrintMethodService;
import com.stockflow.product.internal.service.PrintOptionService;
import com.stockflow.product.internal.service.PrintRuleChangeService;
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
 * Print methods and their matrix, the history of the whole print configuration and "look a variant up"
 * (design-3d-print plan §3.5). Declares {@code product-print-methods} for the print configuration's three controllers:
 * one resource, because the Sales Manager edits methods, types and exceptions as one screen.
 *
 * <p>A method is never deleted (plan §3.4): no {@code DELETE} action. Handlers are public so the permission proxy is
 * certain to advise them.</p>
 */
@RestController
@RequestMapping("/api/v1/print-methods")
@Tag(name = "Print methods", description = "Print methods, their matrix, the history, the effective rules")
@PermissionResource(
        code = ProductResources.PRINT_METHODS,
        group = "Product",
        label = "Print methods",
        route = "/admin/print-methods",
        apiPath = "/api/v1/print-methods",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE})
class PrintMethodController {

    private final PrintMethodService methods;
    private final PrintRuleChangeService changes;
    private final PrintOptionService options;
    private final PrintRuleWebMapper mapper;

    PrintMethodController(PrintMethodService methods, PrintRuleChangeService changes, PrintOptionService options,
                          PrintRuleWebMapper mapper) {
        this.methods = methods;
        this.changes = changes;
        this.options = options;
        this.mapper = mapper;
    }

    @GetMapping
    @Operation(summary = "The print methods with their matrix and usage, by sort order then code")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<List<PrintMethodResponse>> list(@RequestParam(required = false) String status) {
        PrintConfigStatus filter = PrintRuleWebMapper.parse(PrintConfigStatus.class, status, "status");
        return ApiResponse.ok(methods.list(filter).stream().map(mapper::toResponse).toList());
    }

    @GetMapping("/{id}")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<PrintMethodResponse> get(@PathVariable UUID id) {
        return ApiResponse.ok(mapper.toResponse(methods.get(id)));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create an ACTIVE print method with its matrix",
            description = "A rule broken is 400 PRINT_RULE_INVALID naming the field (cells[i].field for a cell); a "
                    + "code or name taken is 409 PRINT_METHOD_CODE_TAKEN / PRINT_METHOD_NAME_TAKEN; a cell naming no "
                    + "type is 404 PRINT_PRODUCT_TYPE_NOT_FOUND.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.CREATE)
    public ApiResponse<PrintMethodResponse> create(@RequestBody PrintMethodRequest request,
                                                   @AuthenticatedUser CurrentUser user) {
        if (request.code() == null || request.code().isBlank()) {
            throw PrintRules.invalid("code", "NotBlank", "The code is required");
        }
        return ApiResponse.ok(mapper.toResponse(methods.create(request.code(), mapper.toEdit(request),
                request.note(), user.userId())));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Save a method's specification and, when cells is sent, its whole matrix",
            description = "Every field left out keeps the stored value; customerNote sent empty removes the note; "
                    + "cells sent replaces the matrix (a cell not listed is removed). The version read is required: "
                    + "409 OPTIMISTIC_LOCK when the method changed since. A save that changes nothing writes nothing.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintMethodResponse> update(@PathVariable UUID id, @RequestBody PrintMethodRequest request,
                                                   @AuthenticatedUser CurrentUser user) {
        if (request.version() == null) {
            throw PrintRules.invalid("version", "NotNull", "The version read is required");
        }
        return ApiResponse.ok(mapper.toResponse(methods.update(id, request.version(), mapper.toEdit(request),
                request.note(), user.userId())));
    }

    @PostMapping("/{id}/impact")
    @Operation(summary = "Preview a save: which active templates and variants would lose, change or gain an option of "
            + "the method, and how many designs waiting for review it may make stale. Writes nothing",
            description = "The same body as PUT, read the same way (fields left out keep the stored value) and refused "
                    + "the same way: 409 OPTIMISTIC_LOCK, 400 PRINT_RULE_INVALID, 409 PRINT_METHOD_NAME_TAKEN, 404 "
                    + "PRINT_METHOD_NOT_FOUND / PRINT_PRODUCT_TYPE_NOT_FOUND.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintMethodImpactResponse> impact(@PathVariable UUID id,
                                                         @RequestBody PrintMethodRequest request) {
        if (request.version() == null) {
            throw PrintRules.invalid("version", "NotNull", "The version read is required");
        }
        PrintMethodService.Impact impact = methods.impact(id, request.version(), mapper.toEdit(request));
        return ApiResponse.ok(new PrintMethodImpactResponse(impact.methodId(), impact.templatesLosing(),
                impact.templatesChanging(), impact.templatesGaining(), impact.variantsLosing(),
                impact.variantsChanging(), impact.variantsGaining(), impact.pendingReviews(),
                impact.templates().stream().map(t -> new PrintMethodImpactResponse.Template(t.templateId(), t.code(),
                        t.variantId(), names(t.lost()), names(t.changed()), names(t.gained()))).toList()));
    }

    private static List<String> names(List<? extends Enum<?>> layouts) {
        return layouts.stream().map(Enum::name).toList();
    }

    @PostMapping("/{id}/activation")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintMethodResponse> activate(@PathVariable UUID id,
                                                     @Valid @RequestBody PrintVersionRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(methods.activate(id, request.version(), request.note(),
                user.userId())));
    }

    @PostMapping("/{id}/deactivation")
    @Operation(summary = "No longer offered: drafts on it choose again, approved designs keep what they froze",
            description = "Never refused for its usage; the response's usage says who it touches.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintMethodResponse> deactivate(@PathVariable UUID id,
                                                       @Valid @RequestBody PrintVersionRequest request,
                                                       @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(mapper.toResponse(methods.deactivate(id, request.version(), request.note(),
                user.userId())));
    }

    @GetMapping("/changes")
    @Operation(summary = "The history of the print configuration, newest first",
            description = "Every filter optional; tier METHOD, PRODUCT_TYPE, MATRIX_CELL, VARIANT_RULE, VARIANT_TYPE, "
                    + "MATERIAL. "
                    + "Rows of one save share changeSetId.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<PageResponse<PrintRuleChangeResponse>> changes(
            @RequestParam(required = false) UUID printMethodId,
            @RequestParam(required = false) UUID printProductTypeId,
            @RequestParam(required = false) UUID variantId,
            @RequestParam(required = false) String tier,
            @RequestParam(required = false) String printLayout,
            @RequestParam(required = false) UUID printMaterialId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + Pages.DEFAULT_PAGE_SIZE) int size) {
        PrintRuleChangeService.Filter filter = new PrintRuleChangeService.Filter(printMethodId, printProductTypeId,
                variantId, PrintRuleWebMapper.parse(PrintRuleTier.class, tier, "tier"),
                PrintRuleWebMapper.parse(PrintLayout.class, printLayout, "printLayout"), printMaterialId);
        return ApiResponse.ok(Pages.toResponse(changes.changes(filter, page, size), mapper::toResponse));
    }

    @GetMapping("/effective")
    @Operation(summary = "Look a variant up: the effective options of each of its templates",
            description = "By variantId or sku. Each option carries sources (METHOD, MATRIX, EXCEPTION per "
                    + "field) and its fingerprint; incomplete lists the cells offered but impossible, with why. 404 "
                    + "VARIANT_NOT_FOUND.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<EffectivePrintRulesResponse> effective(@RequestParam(required = false) UUID variantId,
                                                              @RequestParam(required = false) String sku) {
        if (variantId == null && (sku == null || sku.isBlank())) {
            throw PrintRules.invalid("variantId", "NotNull", "Name the variant by variantId or sku");
        }
        return ApiResponse.ok(mapper.toResponse(options.ofVariant(variantId, sku == null ? null : sku.strip())));
    }
}
