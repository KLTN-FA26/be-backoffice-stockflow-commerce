package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.order.internal.domain.WarehousePrintTerms;
import com.stockflow.order.internal.service.WarehousePrintProfileService;
import com.stockflow.order.internal.service.WarehousePrintProfileService.Declared;
import com.stockflow.product.api.PrintMethodSummary;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Which print methods each warehouse prints (owner decision 2026-12-22): declared by the Production Coordinator, read by
 * the Sales Manager and the warehouse manager.
 *
 * <p>Handler methods are public, as on {@link OrderController}: the permission aspect needs a proxied public method.</p>
 */
@RestController
@RequestMapping("/api/v1/warehouse-print-profiles")
@Tag(name = "Warehouse print profiles")
@PermissionResource(code = OrderResources.WAREHOUSE_PRINT_PROFILES, group = "Production",
        label = "What each warehouse prints", route = "/production/warehouses",
        apiPath = "/api/v1/warehouse-print-profiles", actions = {Action.READ, Action.UPDATE})
class WarehousePrintProfileController {

    /** What a warehouse prints, as the coordinator declares it. */
    @Schema(name = "WarehousePrintProfileRequest")
    record ProfileRequest(
            @Schema(description = "The version the profile was read at; null when nothing was declared yet") Long version,
            @Schema(description = "Days from sending a production order to the goods in stock; default 14")
            @Min(value = 1, message = "standardLeadDays is 1 to 365")
            @Max(value = 365, message = "standardLeadDays is 1 to 365") Integer standardLeadDays,
            @Schema(description = "The print methods the warehouse prints, replacing those declared; each ACTIVE when "
                    + "first declared. Empty: it prints nothing")
            @NotNull(message = "printMethods is required")
            @Size(max = 50, message = "printMethods holds at most 50 methods")
            List<@Valid @NotNull(message = "a print method is required") MethodRequest> printMethods) {

        /** @throws BusinessException {@code VALIDATION_FAILED} for one method twice */
        Map<UUID, WarehousePrintTerms> terms() {
            Map<UUID, WarehousePrintTerms> terms = new LinkedHashMap<>();
            for (int i = 0; i < printMethods.size(); i++) {
                MethodRequest m = printMethods.get(i);
                if (terms.put(m.id(), new WarehousePrintTerms(m.minOrderQuantity(), m.leadTimeDays())) != null) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A print method is listed twice",
                            List.of(new FieldError("printMethods[" + i + "].id", "Listed twice", "Duplicate")));
                }
            }
            return terms;
        }
    }

    /** A print method the warehouse prints, with what it states for it. */
    @Schema(name = "WarehousePrintMethodRequest")
    record MethodRequest(
            @NotNull(message = "id is required") UUID id,
            @Schema(description = "Pieces; null = the method's default")
            @Min(value = 1, message = "minOrderQuantity is at least 1") Integer minOrderQuantity,
            @Schema(description = "Working days, 1-365; null = the method's default")
            @Min(value = 1, message = "leadTimeDays is 1 to 365") @Max(value = 365, message = "leadTimeDays is 1 to 365")
            Integer leadTimeDays) {
    }

    /** A method the warehouse prints, with the figures it states and those in force: shown, never enforced. */
    @Schema(name = "WarehousePrintMethod")
    record MethodResponse(UUID id, String code, String name,
                          @Schema(description = "ACTIVE or INACTIVE (switched off since it was declared)") String status,
                          @Schema(description = "Pieces the warehouse states; null = the method's default")
                          Integer minOrderQuantity,
                          @Schema(description = "Working days the warehouse states; null = the method's default")
                          Integer leadTimeDays,
                          @Schema(description = "The warehouse's minimum, else the method's; null when neither states one")
                          Integer effectiveMinOrderQuantity,
                          @Schema(description = "The warehouse's lead time, else the method's; null when neither states one")
                          Integer effectiveLeadTimeDays) {
    }

    /** What a warehouse prints. */
    @Schema(name = "WarehousePrintProfile")
    record ProfileResponse(UUID warehouseId, String warehouseCode, String warehouseName, int standardLeadDays,
                           @Schema(description = "In display order; empty: the warehouse prints nothing and takes no "
                                   + "order with a line to print") List<MethodResponse> printMethods,
                           @Schema(description = "Null while nothing was declared for the warehouse") Long version) {

        static ProfileResponse of(Declared d, Map<UUID, PrintMethodSummary> methods) {
            List<MethodResponse> printed = d.profile().printMethods().entrySet().stream()
                    .filter(e -> methods.containsKey(e.getKey()))
                    .sorted(Comparator.comparing(e -> methods.get(e.getKey()),
                            Comparator.comparingInt(PrintMethodSummary::sortOrder)
                                    .thenComparing(PrintMethodSummary::code)))
                    .map(e -> {
                        PrintMethodSummary m = methods.get(e.getKey());
                        WarehousePrintTerms own = e.getValue();
                        WarehousePrintTerms effective = own.effective(m.minOrderQuantity(), m.leadTimeDays());
                        return new MethodResponse(m.id(), m.code(), m.name(), m.status(), own.minOrderQuantity(),
                                own.leadTimeDays(), effective.minOrderQuantity(), effective.leadTimeDays());
                    }).toList();
            return new ProfileResponse(d.warehouse().id(), d.warehouse().code(), d.warehouse().name(),
                    d.profile().standardLeadDays(), printed, d.profile().version());
        }
    }

    private final WarehousePrintProfileService profiles;

    WarehousePrintProfileController(WarehousePrintProfileService profiles) {
        this.profiles = profiles;
    }

    @GetMapping
    @Operation(summary = "Every active warehouse with the print methods it prints and its lead time, by code; one "
            + "nothing was declared for prints nothing")
    @RequiresPermission(resource = OrderResources.WAREHOUSE_PRINT_PROFILES, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<ProfileResponse>> list(@AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        List<Declared> found = profiles.active();
        Map<UUID, PrintMethodSummary> methods = profiles.printMethodsOf(found);
        return ApiResponse.ok(found.stream().map(d -> ProfileResponse.of(d, methods)).toList());
    }

    @GetMapping("/{warehouseId}")
    @Operation(summary = "What one warehouse prints. 404 WAREHOUSE_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.WAREHOUSE_PRINT_PROFILES, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<ProfileResponse> one(@PathVariable UUID warehouseId, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(profiles.get(warehouseId)));
    }

    @PutMapping("/{warehouseId}")
    @Operation(summary = "Declare what a warehouse prints (Production Coordinator), read at `version`: replaces the "
            + "methods and their figures whole. 404 WAREHOUSE_NOT_FOUND, PRINT_METHOD_NOT_FOUND; 409 OPTIMISTIC_LOCK, "
            + "PRINT_METHOD_INACTIVE for a method newly declared")
    @RequiresPermission(resource = OrderResources.WAREHOUSE_PRINT_PROFILES, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProfileResponse> declare(@PathVariable UUID warehouseId,
                                                @Valid @RequestBody ProfileRequest request,
                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(profiles.declare(warehouseId, request.version(), request.standardLeadDays(),
                request.terms())));
    }

    private ProfileResponse view(Declared declared) {
        return ProfileResponse.of(declared, profiles.printMethodsOf(List.of(declared)));
    }
}
