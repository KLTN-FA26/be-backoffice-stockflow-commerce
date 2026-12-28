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
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopPrintTerms;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.order.internal.service.WorkshopService;
import com.stockflow.order.internal.service.WorkshopService.InProgress;
import com.stockflow.order.internal.service.WorkshopService.Shown;
import com.stockflow.product.api.PrintMethodSummary;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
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

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The workshops of the warehouses (owner decision 2026-12-22): kept by the Production Coordinator, read by the Sales Manager
 * and the warehouse manager. None is deleted: one no longer used is taken out of use.
 *
 * <p>Handler methods are public, as on {@link OrderController}: the permission aspect needs a proxied public method.</p>
 */
@RestController
@RequestMapping("/api/v1/workshops")
@Tag(name = "Workshops")
@PermissionResource(code = OrderResources.WORKSHOPS, group = "Production", label = "Workshops",
        route = "/production/workshops", apiPath = "/api/v1/workshops",
        actions = {Action.READ, Action.CREATE, Action.UPDATE})
class WorkshopController {

    /** What the coordinator enters for a workshop. */
    interface Entered {
        String name();
        String managerName();
        String managerPhone();
        Integer standardLeadDays();
        List<MethodRequest> printMethods();

        /** @throws BusinessException {@code VALIDATION_FAILED} for one method twice */
        default Workshop.Details details() {
            Map<UUID, WorkshopPrintTerms> terms = new LinkedHashMap<>();
            for (int i = 0; i < printMethods().size(); i++) {
                MethodRequest m = printMethods().get(i);
                if (terms.put(m.id(), new WorkshopPrintTerms(m.minOrderQuantity(), m.leadTimeDays())) != null) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A print method is listed twice",
                            List.of(new FieldError("printMethods[" + i + "].id", "Listed twice", "Duplicate")));
                }
            }
            return new Workshop.Details(name(), managerName(), managerPhone(), standardLeadDays(), terms);
        }
    }

    @Schema(name = "WorkshopCreateRequest")
    record CreateRequest(
            @NotNull(message = "warehouseId is required") UUID warehouseId,
            @Schema(description = "2-32 letters, digits, '-' or '_'; unique in the system; never changes")
            @NotBlank(message = "code is required")
            @Size(max = 32, message = "code is at most 32 characters") String code,
            @Schema(description = "Unique in the warehouse")
            @NotBlank(message = "name is required")
            @Size(max = 200, message = "name is at most 200 characters") String name,
            @Schema(description = "Who runs it, printed on the production slip")
            @Size(max = 200, message = "managerName is at most 200 characters") String managerName,
            @Size(max = 32, message = "managerPhone is at most 32 characters") String managerPhone,
            @Schema(description = "Days from sending a production order to the goods in stock; default 14")
            @Min(value = 1, message = "standardLeadDays is 1 to 365")
            @Max(value = 365, message = "standardLeadDays is 1 to 365") Integer standardLeadDays,
            @Schema(description = "The print methods it prints, each ACTIVE. Empty: it prints nothing")
            @NotNull(message = "printMethods is required")
            @Size(max = 50, message = "printMethods holds at most 50 methods")
            List<@Valid @NotNull(message = "a print method is required") MethodRequest> printMethods) implements Entered {
    }

    @Schema(name = "WorkshopRequest")
    record ChangeRequest(
            @Schema(description = "The version the workshop was read at")
            @NotNull(message = "version is required") Long version,
            @NotBlank(message = "name is required")
            @Size(max = 200, message = "name is at most 200 characters") String name,
            @Size(max = 200, message = "managerName is at most 200 characters") String managerName,
            @Size(max = 32, message = "managerPhone is at most 32 characters") String managerPhone,
            @Min(value = 1, message = "standardLeadDays is 1 to 365")
            @Max(value = 365, message = "standardLeadDays is 1 to 365") Integer standardLeadDays,
            @Schema(description = "The print methods it prints, replacing those declared; one newly declared is ACTIVE")
            @NotNull(message = "printMethods is required")
            @Size(max = 50, message = "printMethods holds at most 50 methods")
            List<@Valid @NotNull(message = "a print method is required") MethodRequest> printMethods) implements Entered {
    }

    @Schema(name = "WorkshopVersionRequest")
    record VersionRequest(@NotNull(message = "version is required") Long version) {
    }

    /** A print method the workshop prints, with what it states for it. */
    @Schema(name = "WorkshopPrintMethodRequest")
    record MethodRequest(
            @NotNull(message = "id is required") UUID id,
            @Schema(description = "Pieces; null = the method's default")
            @Min(value = 1, message = "minOrderQuantity is at least 1") Integer minOrderQuantity,
            @Schema(description = "Working days, 1-365; null = the method's default")
            @Min(value = 1, message = "leadTimeDays is 1 to 365") @Max(value = 365, message = "leadTimeDays is 1 to 365")
            Integer leadTimeDays) {
    }

    /** A method the workshop prints, with the figures it states and those in force: shown, never enforced. */
    @Schema(name = "WorkshopPrintMethod")
    record MethodResponse(UUID id, String code, String name,
                          @Schema(description = "ACTIVE or INACTIVE (switched off since it was declared)") String status,
                          @Schema(description = "Pieces the workshop states; null = the method's default")
                          Integer minOrderQuantity,
                          @Schema(description = "Working days the workshop states; null = the method's default")
                          Integer leadTimeDays,
                          @Schema(description = "The workshop's minimum, else the method's; null when neither states one")
                          Integer effectiveMinOrderQuantity,
                          @Schema(description = "The workshop's lead time, else the method's; null when neither states one")
                          Integer effectiveLeadTimeDays) {
    }

    /** What still counts on the workshop: taking it out of use refuses nothing, it only stops new work. */
    @Schema(name = "WorkshopUsage")
    record UsageResponse(@Schema(description = "Production orders drawn up for it and not sent: they cannot be sent while "
            + "it is out of use") long draftProductionOrders,
                         @Schema(description = "Production orders sent to it and not over: they go on")
                         long openProductionOrders,
                         @Schema(description = "Plate sets it keeps") long plateSets) {
    }

    @Schema(name = "Workshop")
    record WorkshopResponse(UUID id, UUID warehouseId, String warehouseCode, String warehouseName, String code,
                            String name, String managerName, String managerPhone, int standardLeadDays,
                            Workshop.Status status,
                            @Schema(description = "In display order; empty: it prints nothing")
                            List<MethodResponse> printMethods,
                            @Schema(description = "Null in the list") UsageResponse usage, long version) {

        static WorkshopResponse of(Shown shown, Map<UUID, PrintMethodSummary> methods, WorkshopRepository.Usage usage) {
            Workshop w = shown.workshop();
            List<MethodResponse> printed = w.printMethods().entrySet().stream()
                    .filter(e -> methods.containsKey(e.getKey()))
                    .sorted(Comparator.comparing(e -> methods.get(e.getKey()),
                            Comparator.comparingInt(PrintMethodSummary::sortOrder)
                                    .thenComparing(PrintMethodSummary::code)))
                    .map(e -> {
                        PrintMethodSummary m = methods.get(e.getKey());
                        WorkshopPrintTerms own = e.getValue();
                        WorkshopPrintTerms effective = own.effective(m.minOrderQuantity(), m.leadTimeDays());
                        return new MethodResponse(m.id(), m.code(), m.name(), m.status(), own.minOrderQuantity(),
                                own.leadTimeDays(), effective.minOrderQuantity(), effective.leadTimeDays());
                    }).toList();
            return new WorkshopResponse(w.id(), w.warehouseId(), shown.warehouse().code(), shown.warehouse().name(),
                    w.code(), w.name(), w.managerName(), w.managerPhone(), w.standardLeadDays(), w.status(), printed,
                    usage == null ? null : new UsageResponse(usage.drafts(), usage.printing(), usage.plateSets()),
                    w.version());
        }
    }

    /** How far a workshop is with the production orders sent to it and not over; one received in full leaves the figures. */
    @Schema(name = "WorkshopProgress")
    record ProgressResponse(UUID workshopId, String workshopCode, String workshopName, UUID warehouseId,
                            String warehouseCode, String warehouseName, Workshop.Status status,
                            @Schema(description = "Production orders sent to it and not over") long openProductionOrders,
                            @Schema(description = "Cartons those order") long cartons,
                            @Schema(description = "Of them, handed over to the warehouse and not counted in yet")
                            long awaitingReceiptCartons,
                            @Schema(description = "Of them, counted in") long receivedCartons,
                            @Schema(description = "Of them, still to be made") long remainingCartons) {

        static ProgressResponse of(InProgress row) {
            Workshop w = row.shown().workshop();
            WorkshopRepository.Progress p = row.progress();
            return new ProgressResponse(w.id(), w.code(), w.name(), w.warehouseId(), row.shown().warehouse().code(),
                    row.shown().warehouse().name(), w.status(), p.productionOrders(), p.cartons(), p.awaitingReceipt(),
                    p.received(), p.remaining());
        }
    }

    private final WorkshopService workshops;

    WorkshopController(WorkshopService workshops) {
        this.workshops = workshops;
    }

    @GetMapping
    @Operation(summary = "The workshops, by warehouse then code, with the print methods each prints; filter by warehouse "
            + "and status (ACTIVE, INACTIVE)")
    @RequiresPermission(resource = OrderResources.WORKSHOPS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<WorkshopResponse>> list(@RequestParam(required = false) UUID warehouseId,
                                                    @RequestParam(required = false) Workshop.Status status,
                                                    @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        List<Shown> found = workshops.list(warehouseId, status);
        Map<UUID, PrintMethodSummary> methods = workshops.printMethodsOf(found);
        return ApiResponse.ok(found.stream().map(s -> WorkshopResponse.of(s, methods, null)).toList());
    }

    @GetMapping("/progress")
    @Operation(summary = "How far each workshop is, in cartons over the production orders sent to it and not over: every "
            + "workshop in use, and one out of use while it still prints, by warehouse then code; filter by warehouse. "
            + "A warehouse-bound caller sees those of their warehouses")
    @RequiresPermission(resource = OrderResources.WORKSHOPS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<List<ProgressResponse>> progress(@RequestParam(required = false) UUID warehouseId,
                                                        @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(workshops.progress(warehouseId).stream().map(ProgressResponse::of).toList());
    }

    @GetMapping("/{id}")
    @Operation(summary = "One workshop, with the production orders and plate sets that count on it. 404 WORKSHOP_NOT_FOUND")
    @RequiresPermission(resource = OrderResources.WORKSHOPS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<WorkshopResponse> one(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(workshops.get(id)));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a workshop to an active warehouse (Production Coordinator), in use at once. 404 "
            + "WAREHOUSE_NOT_FOUND, PRINT_METHOD_NOT_FOUND; 409 WORKSHOP_CODE_TAKEN, WORKSHOP_NAME_TAKEN, "
            + "PRINT_METHOD_INACTIVE")
    @RequiresPermission(resource = OrderResources.WORKSHOPS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<WorkshopResponse> create(@Valid @RequestBody CreateRequest request,
                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(workshops.create(request.warehouseId(), request.code(), request.details())));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Change a workshop (Production Coordinator), read at `version`: its print methods and their "
            + "figures are replaced whole; its warehouse and code never change. 404 WORKSHOP_NOT_FOUND, "
            + "PRINT_METHOD_NOT_FOUND; 409 OPTIMISTIC_LOCK, WORKSHOP_NAME_TAKEN, PRINT_METHOD_INACTIVE for a method newly "
            + "declared")
    @RequiresPermission(resource = OrderResources.WORKSHOPS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<WorkshopResponse> change(@PathVariable UUID id, @Valid @RequestBody ChangeRequest request,
                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(workshops.change(id, request.version(), request.details())));
    }

    @PostMapping("/{id}/deactivation")
    @Operation(summary = "Take a workshop out of use: it is given and sent no production order any more; what it was sent "
            + "before goes on. `usage` says what still counts on it. 404 WORKSHOP_NOT_FOUND; 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.WORKSHOPS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<WorkshopResponse> deactivate(@PathVariable UUID id, @Valid @RequestBody VersionRequest request,
                                                    @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(workshops.deactivate(id, request.version())));
    }

    @PostMapping("/{id}/activation")
    @Operation(summary = "Put a workshop back into use. 404 WORKSHOP_NOT_FOUND; 409 OPTIMISTIC_LOCK")
    @RequiresPermission(resource = OrderResources.WORKSHOPS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<WorkshopResponse> activate(@PathVariable UUID id, @Valid @RequestBody VersionRequest request,
                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(workshops.activate(id, request.version())));
    }

    private WorkshopResponse view(Shown shown) {
        return WorkshopResponse.of(shown, workshops.printMethodsOf(List.of(shown)),
                workshops.usageOf(shown.workshop().id()));
    }
}
