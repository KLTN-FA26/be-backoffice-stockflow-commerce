package com.stockflow.order.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProducerPrintTerms;
import com.stockflow.order.internal.service.ProducerService;
import com.stockflow.product.api.PrintMethodSummary;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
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

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The producer catalogue (4A-1, kltn-docs 17 §4.3): kept by the Production Coordinator (00 §2.1, 2026-11-07); read by
 * the Sales Manager, who approves production orders, Sales and the warehouse manager.
 *
 * <p>Handler methods are public, as on {@link OrderController}: the permission aspect needs a proxied public method.</p>
 */
@RestController
@RequestMapping("/api/v1/producers")
@Tag(name = "Producers")
@PermissionResource(code = OrderResources.PRODUCERS, group = "Production", label = "Producers",
        route = "/production/producers", apiPath = "/api/v1/producers",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE})
class ProducerController {

    /** A producer as the coordinator enters it. */
    @Schema(name = "ProducerRequest")
    record ProducerRequest(
            @Schema(description = "2-32 letters, digits, '-' or '_'; upper-cased; never changes", example = "IN-MINHPHAT")
            @Size(max = 32, message = "code is at most 32 characters") String code,
            @NotBlank(message = "name is required") @Size(max = 200, message = "name is at most 200 characters")
            String name,
            @Size(max = 200, message = "contactName is at most 200 characters") String contactName,
            @Size(max = 32, message = "contactPhone is at most 32 characters") String contactPhone,
            @Size(max = 254, message = "email is at most 254 characters") String email,
            @Schema(description = "How a production order reaches the producer: EMAIL (sent by the system, needs an "
                    + "address) or PDF (the coordinator hands the sheet over)") @NotNull(message = "channel is required")
            Producer.Channel channel,
            @Schema(description = "Days from sending an order to the goods at the warehouse; default 14")
            @Min(value = 1, message = "standardLeadDays is 1 to 365") @Max(value = 365, message = "standardLeadDays is 1 to 365")
            Integer standardLeadDays,
            @Size(max = 500, message = "note is at most 500 characters") String note,
            @Schema(description = "Where goods are collected from the producer; a route names only a producer with one "
                    + "(quote rework 18/12)")
            @NotBlank(message = "address is required") @Size(max = 500, message = "address is at most 500 characters")
            String address,
            @Schema(description = "Latitude of the address as picked with Goong, decimal degrees", example = "10.957")
            @NotNull(message = "latitude is required")
            @DecimalMin(value = "-90", message = "latitude is -90 to 90")
            @DecimalMax(value = "90", message = "latitude is -90 to 90")
            BigDecimal latitude,
            @Schema(description = "Longitude of the address as picked with Goong, decimal degrees", example = "106.874")
            @NotNull(message = "longitude is required")
            @DecimalMin(value = "-180", message = "longitude is -180 to 180")
            @DecimalMax(value = "180", message = "longitude is -180 to 180")
            BigDecimal longitude,
            @Schema(description = "On update: ACTIVE, or INACTIVE to take no new production order") Producer.Status status,
            @Schema(description = "On update: the version the producer was read at") Long version,
            @Schema(description = "The print methods it can do, by id, each ACTIVE when first declared. Empty: none "
                    + "declared, it takes every method. On update, absent keeps those declared")
            @Size(max = 50, message = "printMethodIds holds at most 50 methods") Set<UUID> printMethodIds,
            @Schema(description = "The print methods it can do, each with the minimum order quantity and lead time it "
                    + "states for it (null: the method's default). Replaces methods and figures whole; send it or "
                    + "printMethodIds, not both. printMethodIds alone keeps the figures of the methods it keeps")
            @Size(max = 50, message = "printMethods holds at most 50 methods")
            List<@Valid @NotNull(message = "a print method is required") PrintMethodTermsRequest> printMethods
    ) {
        Producer.Details details() {
            return new Producer.Details(name, contactName, contactPhone, email, channel, standardLeadDays, note);
        }

        /**
         * The methods with their figures, or null when {@code printMethods} was not sent.
         *
         * @throws BusinessException {@code VALIDATION_FAILED} when both lists are sent, or one method twice
         */
        Map<UUID, ProducerPrintTerms> printMethodTerms() {
            if (printMethods == null) {
                return null;
            }
            if (printMethodIds != null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "Send printMethods or printMethodIds, not both",
                        List.of(new FieldError("printMethods", "Send printMethods or printMethodIds, not both",
                                "Exclusive")));
            }
            Map<UUID, ProducerPrintTerms> terms = new LinkedHashMap<>();
            for (int i = 0; i < printMethods.size(); i++) {
                PrintMethodTermsRequest m = printMethods.get(i);
                if (terms.put(m.id(), new ProducerPrintTerms(m.minOrderQuantity(), m.leadTimeDays())) != null) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A print method is listed twice",
                            List.of(new FieldError("printMethods[" + i + "].id", "Listed twice", "Duplicate")));
                }
            }
            return terms;
        }
    }

    /** A print method a producer declares, with what it states for it. */
    @Schema(name = "ProducerPrintMethodTermsRequest")
    record PrintMethodTermsRequest(
            @NotNull(message = "id is required") UUID id,
            @Schema(description = "Pieces; null = the method's default")
            @Min(value = 1, message = "minOrderQuantity is at least 1") Integer minOrderQuantity,
            @Schema(description = "Working days, 1-365; null = the method's default")
            @Min(value = 1, message = "leadTimeDays is 1 to 365") @Max(value = 365, message = "leadTimeDays is 1 to 365")
            Integer leadTimeDays) {
    }

    /**
     * A print method a producer declares, as the producer screen names it, with the figures it states and those in
     * force (its own, else the method's): shown, never enforced.
     */
    @Schema(name = "ProducerPrintMethod")
    record PrintMethodRef(UUID id, String code, String name,
                          @Schema(description = "ACTIVE or INACTIVE (switched off since it was declared)")
                          String status,
                          @Schema(description = "Pieces the producer states; null = the method's default")
                          Integer minOrderQuantity,
                          @Schema(description = "Working days the producer states; null = the method's default")
                          Integer leadTimeDays,
                          @Schema(description = "The producer's minimum, else the method's; null when neither states one")
                          Integer effectiveMinOrderQuantity,
                          @Schema(description = "The producer's lead time, else the method's; null when neither states one")
                          Integer effectiveLeadTimeDays) {
    }

    /** A producer of the catalogue. */
    @Schema(name = "Producer")
    record ProducerResponse(UUID id, String code, String name, String contactName, String contactPhone, String email,
                            Producer.Channel channel, int standardLeadDays, Producer.Status status, String note,
                            long version,
                            @Schema(description = "Where goods are collected; null for a producer registered before "
                                    + "it was asked") String address,
                            @Schema(description = "Latitude of the address as picked with Goong; absent when not "
                                    + "kept") BigDecimal latitude,
                            @Schema(description = "Longitude of the address as picked with Goong; absent when not "
                                    + "kept") BigDecimal longitude,
                            @Schema(description = "The print methods it declares, in display order; empty when it "
                                    + "takes every method") List<PrintMethodRef> printMethods) {
        static ProducerResponse of(Producer p, Map<UUID, PrintMethodSummary> methods) {
            List<PrintMethodRef> declared = p.printMethodIds().stream().map(methods::get)
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparingInt(PrintMethodSummary::sortOrder)
                            .thenComparing(PrintMethodSummary::code))
                    .map(m -> {
                        ProducerPrintTerms own = p.printTermsOf(m.id());
                        ProducerPrintTerms effective = own.effective(m.minOrderQuantity(), m.leadTimeDays());
                        return new PrintMethodRef(m.id(), m.code(), m.name(), m.status(), own.minOrderQuantity(),
                                own.leadTimeDays(), effective.minOrderQuantity(), effective.leadTimeDays());
                    }).toList();
            return new ProducerResponse(p.id(), p.code(), p.name(), p.contactName(), p.contactPhone(), p.email(),
                    p.channel(), p.standardLeadDays(), p.status(), p.note(), p.version(), p.address(), p.latitude(), p.longitude(), declared);
        }
    }

    private final ProducerService producers;

    ProducerController(ProducerService producers) {
        this.producers = producers;
    }

    @GetMapping
    @Operation(summary = "The producers, by name; search the code or the name, filter by status")
    @RequiresPermission(resource = OrderResources.PRODUCERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<PageResponse<ProducerResponse>> list(@RequestParam(required = false) String q,
                                                            @RequestParam(required = false) Producer.Status status,
                                                            @RequestParam(defaultValue = "0") int page,
                                                            @RequestParam(required = false) Integer size,
                                                            @RequestParam(required = false) String sort,
                                                            @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        PageResponse<Producer> found = producers.list(q, status, page, size == null ? Pages.DEFAULT_PAGE_SIZE : size,
                sort);
        Map<UUID, PrintMethodSummary> methods = producers.printMethodsOf(found.items());
        return ApiResponse.ok(found.map(p -> ProducerResponse.of(p, methods)));
    }

    @GetMapping("/{id}")
    @Operation(summary = "One producer")
    @RequiresPermission(resource = OrderResources.PRODUCERS, action = Action.READ, scope = DataScope.ALL)
    public ApiResponse<ProducerResponse> one(@PathVariable UUID id, @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(producers.get(id)));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Register a producer (Production Coordinator). 409 PRODUCER_CODE_TAKEN; 404 "
            + "PRINT_METHOD_NOT_FOUND; 409 PRINT_METHOD_INACTIVE")
    @RequiresPermission(resource = OrderResources.PRODUCERS, action = Action.CREATE, scope = DataScope.ALL)
    public ApiResponse<ProducerResponse> register(@Valid @RequestBody ProducerRequest request,
                                                  @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(producers.register(request.code(), request.details(),
                request.printMethodIds(), request.printMethodTerms(), request.address(), request.latitude(),
                request.longitude())));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Edit a producer, or take it out of use (INACTIVE) - read at `version`. The code never "
            + "changes; `printMethodIds` and `printMethods` absent keep the declared methods. 404 PRINT_METHOD_NOT_FOUND; 409 PRINT_METHOD_INACTIVE "
            + "for a method newly declared")
    @RequiresPermission(resource = OrderResources.PRODUCERS, action = Action.UPDATE, scope = DataScope.ALL)
    public ApiResponse<ProducerResponse> update(@PathVariable UUID id, @Valid @RequestBody ProducerRequest request,
                                                @AuthenticatedUser CurrentUser user) {
        ScopeGuards.requireBackOffice(user);
        return ApiResponse.ok(view(producers.update(id, request.version() == null ? -1
                : request.version(), request.details(), request.status(), request.printMethodIds(),
                request.printMethodTerms(), request.address(), request.latitude(), request.longitude())));
    }

    private ProducerResponse view(Producer producer) {
        return ProducerResponse.of(producer, producers.printMethodsOf(List.of(producer)));
    }
}
