package com.stockflow.design.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.design.internal.controller.dto.DesignLibraryGroupRequest;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.service.DesignLibraryGroupService;
import com.stockflow.design.internal.service.DesignLibraryGroupService.GroupView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.UUID;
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

/** The groups of the design library (kltn-docs 12 §4.13). Handlers are public so the permission proxy advises them. */
@RestController
@RequestMapping("/api/v1/design-library-groups")
@Tag(name = "Design library groups", description = "The headings the studio's backgrounds, elements and text templates are under")
class DesignLibraryGroupController {

    private final DesignLibraryGroupService groups;

    DesignLibraryGroupController(DesignLibraryGroupService groups) {
        this.groups = groups;
    }

    @GetMapping
    @Operation(summary = "A kind's groups in their order, with how many items each holds")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.READ)
    public ApiResponse<List<GroupView>> list(@RequestParam LibraryKind kind) {
        return ApiResponse.ok(groups.list(kind));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Add a group", description = "409 DESIGN_LIBRARY_NAME_TAKEN.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.CREATE)
    public ApiResponse<GroupView> create(@RequestBody DesignLibraryGroupRequest request) {
        return ApiResponse.ok(groups.create(required("kind", request.kind()), request.name(), request.sortOrder()));
    }

    @PutMapping("/{id}")
    @Operation(summary = "Rename or order a group; its kind never changes",
            description = "409 OPTIMISTIC_LOCK when it changed since version; 409 DESIGN_LIBRARY_NAME_TAKEN.")
    @RequiresPermission(resource = DesignResources.LIBRARY, action = Action.UPDATE)
    public ApiResponse<GroupView> update(@PathVariable UUID id, @RequestBody DesignLibraryGroupRequest request) {
        return ApiResponse.ok(groups.update(id, required("version", request.version()), request.name(),
                request.sortOrder()));
    }

    private static <T> T required(String field, T value) {
        if (value == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, field + " is required",
                    List.of(new FieldError(field, field + " is required", "NotNull")));
        }
        return value;
    }
}
