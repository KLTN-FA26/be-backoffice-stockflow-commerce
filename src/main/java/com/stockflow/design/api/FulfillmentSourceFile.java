package com.stockflow.design.api;

import java.time.Instant;
import java.util.UUID;

/**
 * A short-lived link to one {@link ConfirmedSourceFile}, issued only once the stored original is still the one frozen
 * at approval (task 3.3).
 */
public record FulfillmentSourceFile(UUID sourceFileId, String format, String originalName, String contentType,
                                    long sizeBytes, String checksum, String url, Instant expiresAt) { }
