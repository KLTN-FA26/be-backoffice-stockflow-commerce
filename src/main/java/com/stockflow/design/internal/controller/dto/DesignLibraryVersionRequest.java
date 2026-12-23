package com.stockflow.design.internal.controller.dto;

import jakarta.validation.constraints.NotNull;

/** The version an action on a library item is based on. */
public record DesignLibraryVersionRequest(@NotNull Long version) {
}
