package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.i18n.Messages;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.StorageException;
import com.stockflow.design.internal.controller.dto.ArtifactDownloadResponse;
import com.stockflow.design.internal.controller.dto.DesignLibraryItemRequest;
import com.stockflow.design.internal.controller.dto.DesignLibraryReadingResponse;
import com.stockflow.design.internal.controller.dto.DesignLibraryVersionRequest;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.service.DesignLibraryItemService;
import com.stockflow.design.internal.service.DesignLibraryItemService.ItemView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.io.IOException;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.data.domain.Sort;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * The design library's items as the back office keeps them (kltn-docs 12 §4.13). The customer's studio reads the shown
 * ones from {@link DesignLibraryStudioController}. Handlers are public so the permission proxy advises them.
 */
@RestController
@RequestMapping("/api/v1/design-library-items")
@PermissionResource(code = DesignResources.LIBRARY, group = "Design", label = "Design library",
        route = "/design-library", apiPath = "/api/v1/design-library-items",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE, Action.DELETE})
@Tag(name = "Design library items", description = "The studio's backgrounds and elements, added from SVG files")
class DesignLibraryItemController {

    private static final String GROUP = "group";
    private static final SortWhitelist SORT = SortWhitelist
            .of("name", GROUP, "colourCount", "status", "sortOrder").withDefaultUpdated();

    private final DesignLibraryItemService items;
    private final Messages messages;

    DesignLibraryItemController(DesignLibraryItemService items, Messages messages) {
        this.items = items;
        this.messages = messages;
    }

    @GetMapping
    @Operation(summary = "A kind's items, hidden ones included; q matches the name whatever its case or diacritics")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.READ)
    public ApiResponse<PageResponse<ItemView>> list(@RequestParam LibraryKind kind,
            @RequestParam(required = false) String q, @RequestParam(required = false) UUID groupId,
            @RequestParam(required = false) LibraryStatus status,
            @RequestParam(required = false) Integer colourCount, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size, @RequestParam(required = false) String sort) {
        var filter = new DesignLibraryItemService.Filter(kind, q, groupId, status, colourCount);
        return ApiResponse.ok(Pages.toResponse(items.search(filter, Pages.of(page, size, order(sort))),
                Function.identity()));
    }

    /** By group means as the page lists the groups: their order, then their name. */
    private static Sort order(String sort) {
        return Sort.by(SORT.parse(sort).stream().flatMap(o -> GROUP.equals(o.getProperty())
                ? java.util.stream.Stream.of(o.withProperty("group.sortOrder"), o.withProperty("group.name"))
                : java.util.stream.Stream.of(o)).toList());
    }

    @PostMapping(path = "/readings", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "What an SVG would become (multipart part 'file'): its drawing, or every reason it cannot be "
            + "used. Keeps nothing.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.CREATE)
    @RateLimit(limit = 600, perSeconds = 3600, key = RateLimit.Key.USER, bucket = "design-library")
    public ApiResponse<DesignLibraryReadingResponse> read(@RequestPart("file") MultipartFile file,
                                                          @RequestParam LibraryKind kind) {
        var reading = uploaded(file, upload -> items.read(kind, upload));
        var drawing = reading.drawing();
        return ApiResponse.ok(new DesignLibraryReadingResponse(
                reading.problems().stream().map(problem -> new DesignLibraryReadingResponse.Problem(
                        problem.code().name(), messages.refusal(DesignLibraryItemService.messageKey(problem),
                                problem.code().name(), problem.args().values().toArray()))).toList(),
                drawing == null ? null : new DesignLibraryReadingResponse.Drawing(drawing.width(), drawing.height(),
                        drawing.shapes(), drawing.colours(), drawing.key())));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a hidden item from an SVG (multipart part 'file')", description = "422 "
            + "DESIGN_LIBRARY_DRAWING_REFUSED with every reason on field file; 409 DESIGN_LIBRARY_NAME_TAKEN.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.CREATE)
    @RateLimit(limit = 600, perSeconds = 3600, key = RateLimit.Key.USER, bucket = "design-library")
    public ApiResponse<ItemView> create(@RequestPart("file") MultipartFile file,
            @RequestParam LibraryKind kind, @RequestParam(required = false) String name,
            @RequestParam(required = false) UUID groupId, @RequestParam(required = false) Integer sortOrder) {
        return ApiResponse.ok(uploaded(file,
                upload -> items.create(kind, name, groupId, sortOrder, upload)));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Rename, move or order an item", description = "409 OPTIMISTIC_LOCK when it changed since "
            + "version; 409 DESIGN_LIBRARY_NAME_TAKEN.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<ItemView> update(@PathVariable UUID id,
                                                         @Valid @RequestBody DesignLibraryItemRequest request) {
        return ApiResponse.ok(items.update(id, request.version(), request.name(), request.groupId(),
                request.sortOrder()));
    }

    @PutMapping(path = "/{id}/drawing", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Give an item another SVG (multipart part 'file'); designs that used the old one keep it")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    @RateLimit(limit = 600, perSeconds = 3600, key = RateLimit.Key.USER, bucket = "design-library")
    public ApiResponse<ItemView> redraw(@PathVariable UUID id,
            @RequestPart("file") MultipartFile file, @RequestParam long version) {
        return ApiResponse.ok(uploaded(file, upload -> items.redraw(id, version, upload)));
    }

    @PostMapping("/{id}/activation")
    @Operation(summary = "Show an item to customers")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<ItemView> activate(@PathVariable UUID id,
                                                           @Valid @RequestBody DesignLibraryVersionRequest request) {
        return ApiResponse.ok(items.switchTo(id, request.version(), LibraryStatus.ACTIVE));
    }

    @PostMapping("/{id}/deactivation")
    @Operation(summary = "Hide an item from customers; designs that used it keep it")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<ItemView> deactivate(@PathVariable UUID id,
                                                             @Valid @RequestBody DesignLibraryVersionRequest request) {
        return ApiResponse.ok(items.switchTo(id, request.version(), LibraryStatus.INACTIVE));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete an item and its file; designs that used it keep it")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.DELETE)
    public void delete(@PathVariable UUID id, @RequestParam long version) {
        items.delete(id, version);
    }

    @GetMapping("/{id}/source-url")
    @Operation(summary = "A short link that saves the item's SVG")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.READ)
    public ResponseEntity<ApiResponse<ArtifactDownloadResponse>> source(@PathVariable UUID id) {
        var link = items.source(id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(new ArtifactDownloadResponse(link.url(), link.expiresAt())));
    }

    private static <T> T uploaded(MultipartFile file, Function<FileUpload, T> use) {
        try (var content = file.getInputStream()) {
            return use.apply(new FileUpload(file.getOriginalFilename(), file.getContentType(), file.getSize(),
                    content));
        } catch (IOException ex) {
            throw new StorageException("Could not read the multipart upload", ex);
        }
    }
}
