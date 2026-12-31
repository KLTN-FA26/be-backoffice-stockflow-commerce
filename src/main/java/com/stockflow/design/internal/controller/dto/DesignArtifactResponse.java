package com.stockflow.design.internal.controller.dto;

import com.stockflow.design.api.DesignArtifactRole;

import java.time.Instant;
import java.util.UUID;

/**
 * A design's file. {@code documentChecksum} names the layout a customer's file was rendered from; absent otherwise.
 * {@code outdated}, in a list only: the design waits for a review and this submitted file no longer fits its layout, its
 * template or its print rule, so an approval would be refused {@code DESIGN_FILES_OUTDATED}; absent for a file no review
 * is about.
 */
public record DesignArtifactResponse(UUID artifactId, UUID designId, DesignArtifactRole role,
                                     String originalName, String contentType, long sizeBytes, Instant storedAt,
                                     String checksum, String documentChecksum, Boolean outdated) {
}
