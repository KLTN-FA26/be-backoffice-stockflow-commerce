package com.stockflow.product.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.product.internal.controller.dto.PrintVariantRuleRequest;
import com.stockflow.product.internal.controller.dto.PrintVariantRuleResponse;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.service.PrintVariantRuleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * A variant's exceptions to the print matrix (design-3d-print plan §3.2 tier 3, §3.5), under
 * {@code product-print-methods} (declared on {@link PrintMethodController}). Written one cell at a time, by
 * (variant, method, layout); always with a reason. Handlers are public so the permission proxy is certain to advise
 * them.
 */
@RestController
@RequestMapping("/api/v1/print-variant-rules")
@Tag(name = "Print variant exceptions", description = "A variant's exceptions to the print matrix")
class PrintVariantRuleController {

    private final PrintVariantRuleService rules;
    private final PrintRuleWebMapper mapper;

    PrintVariantRuleController(PrintVariantRuleService rules, PrintRuleWebMapper mapper) {
        this.rules = rules;
        this.mapper = mapper;
    }

    @GetMapping
    @Operation(summary = "The exceptions of a variant, of a method, or both; by SKU, method, layout")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.READ)
    public ApiResponse<List<PrintVariantRuleResponse>> list(@RequestParam(required = false) UUID variantId,
                                                            @RequestParam(required = false) UUID printMethodId) {
        return ApiResponse.ok(rules.list(variantId, printMethodId).stream().map(mapper::toResponse).toList());
    }

    @PutMapping
    @Operation(summary = "Write the exception of one cell (variant, method, layout)",
            description = "Upsert: version is the exception read, left out when there was none (else 409 "
                    + "OPTIMISTIC_LOCK). reason is required (400 PRINT_RULE_INVALID); allowed=false sends no value. "
                    + "404 VARIANT_NOT_FOUND / PRINT_METHOD_NOT_FOUND; 409 PRINT_METHOD_INACTIVE.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public ApiResponse<PrintVariantRuleResponse> put(@Valid @RequestBody PrintVariantRuleRequest request,
                                                     @AuthenticatedUser CurrentUser user) {
        PrintLayout layout = PrintRuleWebMapper.parse(PrintLayout.class, request.printLayout(), "printLayout");
        return ApiResponse.ok(mapper.toResponse(rules.put(request.variantId(), request.printMethodId(), layout,
                request.allowed(), mapper.toValues(request), request.reason(), request.version(), request.note(),
                user.userId())));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Remove an exception: the cell follows the matrix again",
            description = "404 PRINT_VARIANT_RULE_NOT_FOUND; 409 OPTIMISTIC_LOCK when it changed since version.")
    @RequiresPermission(resource = ProductResources.PRINT_METHODS, action = Action.UPDATE)
    public void delete(@PathVariable UUID id, @RequestParam long version,
                       @RequestParam(required = false) String note, @AuthenticatedUser CurrentUser user) {
        rules.delete(id, version, note, user.userId());
    }
}
