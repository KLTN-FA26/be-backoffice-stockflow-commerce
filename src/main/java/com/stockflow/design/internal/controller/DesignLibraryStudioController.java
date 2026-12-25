package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.design.internal.controller.dto.DesignLibraryStudioResponse;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.service.DesignLibraryItemService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The design library as a customer's studio offers it (kltn-docs 12 §4.13 step 45): the shown items with their
 * outlines, so the studio paints them itself and copies the one placed into the design. Guarded by reading designs, as
 * {@link DesignFontController} is; it names no file and no person.
 */
@RestController
@Tag(name = "Design library items", description = "The studio's backgrounds and elements, added from SVG files")
class DesignLibraryStudioController {

    private final DesignLibraryItemService items;

    DesignLibraryStudioController(DesignLibraryItemService items) {
        this.items = items;
    }

    @GetMapping("/api/v1/design-library-items/studio")
    @Operation(summary = "The shown items of a kind with their outlines, in the studio's order, and their groups")
    @RequiresPermission(resource = DesignResources.DESIGNS, action = Action.READ)
    public ApiResponse<DesignLibraryStudioResponse> studio(@RequestParam LibraryKind kind) {
        var shown = items.shown(kind);
        return ApiResponse.ok(new DesignLibraryStudioResponse(
                shown.stream().map(item -> new DesignLibraryStudioResponse.Group(item.groupId(), item.groupName(),
                        item.groupSortOrder())).distinct().toList(),
                shown.stream().map(item -> new DesignLibraryStudioResponse.Item(item.id(), item.groupId(),
                        item.name(), item.key(), item.colours(), item.width(), item.height(), item.shapes()))
                        .toList()));
    }
}
