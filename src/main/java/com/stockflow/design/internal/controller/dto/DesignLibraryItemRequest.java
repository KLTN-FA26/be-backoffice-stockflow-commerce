package com.stockflow.design.internal.controller.dto;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/** What of a library item changes without another file. */
public record DesignLibraryItemRequest(String name, UUID groupId, Integer sortOrder, @NotNull Long version) {
}
