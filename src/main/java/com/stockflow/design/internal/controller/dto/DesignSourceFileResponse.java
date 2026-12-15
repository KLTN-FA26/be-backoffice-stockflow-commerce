package com.stockflow.design.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * A source file of a design (task 4.3). {@code format} is AI, PDF, EPS, SVG or CDR, as the server recognised it from
 * the file's extension and first bytes; {@code contentType} is the type it assigned to that format. {@code assetId} is
 * the design image drawn from this file, or null.
 */
public record DesignSourceFileResponse(UUID sourceFileId, UUID designId, UUID assetId, String format,
                                       String originalName, String contentType, long sizeBytes, String checksum,
                                       Instant storedAt) {
}
