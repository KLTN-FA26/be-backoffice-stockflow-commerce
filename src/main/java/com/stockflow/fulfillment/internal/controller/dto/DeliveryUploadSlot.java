package com.stockflow.fulfillment.internal.controller.dto;

import com.stockflow.common.storage.UploadSlot;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Permission to upload one file of a delivery straight to the object store (contract P5): PUT the file to
 * {@code uploadUrl} with exactly {@code headers}, then name {@code uploadId} in the delivery. The URL is a short-lived
 * credential.
 */
public record DeliveryUploadSlot(UUID uploadId, String method, String uploadUrl, Map<String, String> headers,
                                 Instant expiresAt) {

    public static DeliveryUploadSlot of(UploadSlot slot) {
        return new DeliveryUploadSlot(slot.uploadId(), slot.method(), slot.url(), slot.headers(), slot.expiresAt());
    }
}
