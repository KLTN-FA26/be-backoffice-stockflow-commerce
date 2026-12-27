package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.design.internal.controller.dto.DesignLibrarySampleRequest;
import com.stockflow.design.internal.controller.dto.DesignLibrarySampleResponse;
import com.stockflow.design.internal.controller.dto.DesignLibraryVersionRequest;
import com.stockflow.design.internal.domain.LibrarySample;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.service.DesignLibrarySampleService;
import com.stockflow.design.internal.service.DesignLibrarySampleService.DrawingView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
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

/**
 * The design library's finished samples (kltn-docs 12 §4.13 steps 51-53): put together in the back office under the
 * library's own permissions, read by the customer's studio under reading designs. The outlines are read apart, one
 * drawing at a time: together they weigh over a megabyte and most of them are not looked at. Handlers are public so the
 * permission proxy advises them.
 */
@RestController
@RequestMapping("/api/v1/design-library-samples")
@Tag(name = "Design library samples", description = "The studio's finished samples, put together in the back office")
class DesignLibrarySampleController {

    private static final SortWhitelist SORT = SortWhitelist
            .of("name", "layout", "status", "cupPlace", "bowlPlace", "boxPlace", "bagPlace").withDefaultUpdated();

    private final DesignLibrarySampleService samples;

    DesignLibrarySampleController(DesignLibrarySampleService samples) {
        this.samples = samples;
    }

    @GetMapping
    @Operation(summary = "The samples, hidden ones included; q matches the name whatever its case or diacritics",
            description = "family keeps the samples offered for that kind of product; sort by its place, "
                    + "such as cupPlace, for the order customers see.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.READ)
    public ApiResponse<PageResponse<DesignLibrarySampleResponse>> list(@RequestParam(required = false) String q,
            @RequestParam(required = false) LibraryStatus status,
            @RequestParam(required = false) LibrarySample.Layout layout,
            @RequestParam(required = false) LibrarySample.Family family,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String sort) {
        var filter = new DesignLibrarySampleService.Filter(q, status, layout, family);
        return ApiResponse.ok(Pages.toResponse(samples.search(filter, Pages.of(page, size, SORT.parse(sort))),
                DesignLibrarySampleResponse::of));
    }

    @GetMapping("/{id}")
    @Operation(summary = "One sample, to edit it")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.READ)
    public ApiResponse<DesignLibrarySampleResponse> get(@PathVariable UUID id) {
        return ApiResponse.ok(DesignLibrarySampleResponse.of(samples.get(id)));
    }

    @GetMapping("/drawings/{key}")
    @Operation(summary = "The outlines of a drawing the samples keep, to preview them")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.READ)
    public ApiResponse<DrawingView> drawing(@PathVariable String key) {
        return ApiResponse.ok(samples.drawing(key));
    }

    @GetMapping("/studio")
    @Operation(summary = "The shown samples, for the studio to lay out; no outlines")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.READ)
    public ApiResponse<DesignLibrarySampleResponse.Studio> studio() {
        return ApiResponse.ok(DesignLibrarySampleResponse.Studio.of(samples.shown()));
    }

    @GetMapping("/studio/drawings/{key}")
    @Operation(summary = "The outlines of one drawing of a sample; they never change under a key")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.READ)
    public ApiResponse<DrawingView> studioDrawing(@PathVariable String key) {
        return ApiResponse.ok(samples.drawing(key));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a hidden sample", description = "400 VALIDATION_FAILED with every reason on its field, "
            + "such as pieces[1].inks; 409 DESIGN_LIBRARY_NAME_TAKEN.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.CREATE)
    public ApiResponse<DesignLibrarySampleResponse> create(@RequestBody DesignLibrarySampleRequest request) {
        return ApiResponse.ok(DesignLibrarySampleResponse.of(samples.create(request.name(), request.sample(),
                request.itemIds())));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Change a sample; designs that used it keep what they copied",
            description = "409 OPTIMISTIC_LOCK when it changed since version; 409 DESIGN_LIBRARY_NAME_TAKEN.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<DesignLibrarySampleResponse> update(@PathVariable UUID id,
                                                           @RequestBody DesignLibrarySampleRequest request) {
        if (request.version() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "version is required",
                    List.of(new FieldError("version", "version is required", "NotNull")));
        }
        return ApiResponse.ok(DesignLibrarySampleResponse.of(samples.update(id, request.version(), request.name(),
                request.sample(), request.itemIds())));
    }

    @PostMapping("/{id}/activation")
    @Operation(summary = "Show a sample to customers")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<DesignLibrarySampleResponse> activate(@PathVariable UUID id,
            @Valid @RequestBody DesignLibraryVersionRequest request) {
        return ApiResponse.ok(DesignLibrarySampleResponse.of(samples.switchTo(id, request.version(),
                LibraryStatus.ACTIVE)));
    }

    @PostMapping("/{id}/deactivation")
    @Operation(summary = "Hide a sample from customers; designs that used it keep it")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<DesignLibrarySampleResponse> deactivate(@PathVariable UUID id,
            @Valid @RequestBody DesignLibraryVersionRequest request) {
        return ApiResponse.ok(DesignLibrarySampleResponse.of(samples.switchTo(id, request.version(),
                LibraryStatus.INACTIVE)));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete a sample; designs that used it keep it")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.DELETE)
    public void delete(@PathVariable UUID id, @RequestParam long version) {
        samples.delete(id, version);
    }
}
