package com.stockflow.design.internal.controller.dto;

import com.stockflow.design.internal.domain.LibraryKind;
import io.swagger.v3.oas.annotations.media.Schema;

/** A library group's form; {@code kind} only on creation, {@code version} only on a change. */
public record DesignLibraryGroupRequest(
        LibraryKind kind,
        @Schema(example = "Cà phê và trà", description = "At most 60 characters, unique in its kind")
        String name,
        Integer sortOrder,
        Long version
) {
}
