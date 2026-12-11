package com.stockflow.fulfillment.internal.controller.dto;

import com.stockflow.common.storage.UploadSlotRequest;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * A file of a delivery about to be uploaded (contract P5): what it is for - {@code kind} POD, FAILURE_EVIDENCE, REFUSAL
 * or INCIDENT, checked again when the delivery names it - and the declaration the signed PUT is made for.
 */
public record DeliveryUploadRequest(
        @Size(max = 24) String kind,
        @NotBlank @Size(max = 255) String fileName,
        @NotBlank @Size(max = 100) String contentType,
        @Positive long sizeBytes,
        @NotBlank @Pattern(regexp = "[0-9a-f]{64}", message = "must be a lower-case hex SHA-256")
        @Schema(example = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08") String sha256) {

    public UploadSlotRequest slot() {
        return new UploadSlotRequest(fileName, contentType, sizeBytes, sha256);
    }
}
