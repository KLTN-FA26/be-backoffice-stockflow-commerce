package com.stockflow.design.internal.controller.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * The CUSTOMER_PREVIEW of a confirmed snapshot: {@code url} is private and stops working at {@code expiresAt}.
 * {@code designId} is the design the snapshot froze: its template and files are read there, under the readers of a
 * design (kltn-docs 12 BR-03), which are fewer than those of this picture.
 */
public record SnapshotPreviewResponse(UUID snapshotId, UUID designId, UUID artifactId, String originalName,
                                      String contentType, long sizeBytes, String checksum, String url, Instant expiresAt) {
}
