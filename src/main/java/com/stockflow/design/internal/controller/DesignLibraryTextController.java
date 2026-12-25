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
import com.stockflow.design.internal.controller.dto.DesignLibraryStudioResponse;
import com.stockflow.design.internal.controller.dto.DesignLibraryTextRequest;
import com.stockflow.design.internal.controller.dto.DesignLibraryTextStudioResponse;
import com.stockflow.design.internal.controller.dto.DesignLibraryVersionRequest;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.service.DesignLibraryTextService;
import com.stockflow.design.internal.service.DesignLibraryTextService.TextView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import org.springframework.data.domain.Sort;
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
 * The design library's text templates (kltn-docs 12 §4.13 steps 48-49): composed in the back office under the library's
 * own permissions, read by the customer's studio under reading designs. Handlers are public so the permission proxy
 * advises them.
 */
@RestController
@RequestMapping("/api/v1/design-library-texts")
@Tag(name = "Design library texts", description = "The studio's text templates, composed in the back office")
class DesignLibraryTextController {

    private static final String GROUP = "group";
    private static final SortWhitelist SORT = SortWhitelist
            .of("name", GROUP, "colourCount", "status", "sortOrder").withDefaultUpdated();

    private final DesignLibraryTextService texts;

    DesignLibraryTextController(DesignLibraryTextService texts) {
        this.texts = texts;
    }

    @GetMapping
    @Operation(summary = "The templates, hidden ones included; q matches the name whatever its case or diacritics")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.READ)
    public ApiResponse<PageResponse<TextView>> list(@RequestParam(required = false) String q,
            @RequestParam(required = false) UUID groupId, @RequestParam(required = false) LibraryStatus status,
            @RequestParam(required = false) Integer colourCount, @RequestParam(required = false) String fontCode,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String sort) {
        var filter = new DesignLibraryTextService.Filter(q, groupId, status, colourCount, fontCode);
        return ApiResponse.ok(Pages.toResponse(texts.search(filter, Pages.of(page, size, order(sort))),
                Function.identity()));
    }

    /** By group means as the page lists the groups: their order, then their name. */
    private static Sort order(String sort) {
        return Sort.by(SORT.parse(sort).stream().flatMap(o -> GROUP.equals(o.getProperty())
                ? Stream.of(o.withProperty("group.sortOrder"), o.withProperty("group.name"))
                : Stream.of(o)).toList());
    }

    @GetMapping("/{id}")
    @Operation(summary = "One template, to edit it")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.READ)
    public ApiResponse<TextView> get(@PathVariable UUID id) {
        return ApiResponse.ok(texts.get(id));
    }

    @GetMapping("/studio")
    @Operation(summary = "The shown templates in the studio's order, and their groups")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.READ)
    public ApiResponse<DesignLibraryTextStudioResponse> studio() {
        var shown = texts.shown();
        return ApiResponse.ok(new DesignLibraryTextStudioResponse(
                shown.stream().map(text -> new DesignLibraryStudioResponse.Group(text.groupId(), text.groupName(),
                        text.groupSortOrder())).distinct().toList(),
                shown.stream().map(text -> new DesignLibraryTextStudioResponse.Item(text.id(), text.groupId(),
                        text.name(), text.colours(), text.parts())).toList()));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a hidden template", description = "400 VALIDATION_FAILED with every reason on its field, "
            + "such as parts[2].sizePt; 409 DESIGN_LIBRARY_NAME_TAKEN.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.CREATE)
    public ApiResponse<TextView> create(@RequestBody DesignLibraryTextRequest request) {
        return ApiResponse.ok(texts.create(request.name(), request.groupId(), request.sortOrder(),
                request.template()));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Change a template; designs that used it keep what they copied",
            description = "409 OPTIMISTIC_LOCK when it changed since version; 409 DESIGN_LIBRARY_NAME_TAKEN.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<TextView> update(@PathVariable UUID id, @RequestBody DesignLibraryTextRequest request) {
        if (request.version() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "version is required",
                    List.of(new FieldError("version", "version is required", "NotNull")));
        }
        return ApiResponse.ok(texts.update(id, request.version(), request.name(), request.groupId(),
                request.sortOrder(), request.template()));
    }

    @PostMapping("/{id}/activation")
    @Operation(summary = "Show a template to customers")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<TextView> activate(@PathVariable UUID id,
                                          @Valid @RequestBody DesignLibraryVersionRequest request) {
        return ApiResponse.ok(texts.switchTo(id, request.version(), LibraryStatus.ACTIVE));
    }

    @PostMapping("/{id}/deactivation")
    @Operation(summary = "Hide a template from customers; designs that used it keep it")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<TextView> deactivate(@PathVariable UUID id,
                                            @Valid @RequestBody DesignLibraryVersionRequest request) {
        return ApiResponse.ok(texts.switchTo(id, request.version(), LibraryStatus.INACTIVE));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete a template; designs that used it keep it")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.DELETE)
    public void delete(@PathVariable UUID id, @RequestParam long version) {
        texts.delete(id, version);
    }
}
