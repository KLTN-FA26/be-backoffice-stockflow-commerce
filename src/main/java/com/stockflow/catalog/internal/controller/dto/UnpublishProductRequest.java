package com.stockflow.catalog.internal.controller.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Why a product is taken off the storefront: required, at most 500 characters (kltn-docs 01 §5, chốt lại 2026-12-04,
 * vòng đời mới). A missing or blank reason answers 400 with a field error on {@code reason}.
 */
public record UnpublishProductRequest(@NotBlank @Size(max = 500) String reason) {}
