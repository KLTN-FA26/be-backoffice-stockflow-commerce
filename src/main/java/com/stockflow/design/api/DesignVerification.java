package com.stockflow.design.api;

import java.util.List;
import java.util.UUID;

/**
 * Integrity result is data so fulfillment can persist both MATCH and MISMATCH evidence.
 *
 * <p>A file of the approved bundle the object store no longer holds is named in {@code missingFiles} (by its role) or
 * {@code missingImages} (a customer's original image, by the name it was uploaded with): a business fact about the
 * design - the approved file is gone (kltn-docs 12 BR-10, "File trong kho lưu trữ bị thay / hỏng sau khi duyệt") - and
 * not a store that cannot be reached, which is still thrown as {@code STORAGE_ERROR}. Anything missing means not
 * {@code matching}, and {@code actualChecksum} is null: a bundle short of a file adds up to nothing.</p>
 */
public record DesignVerification(UUID snapshotId, String expectedChecksum, String actualChecksum,
                                 boolean matching, List<DesignArtifactRole> missingFiles, List<String> missingImages) {

    public DesignVerification {
        missingFiles = missingFiles == null ? List.of() : List.copyOf(missingFiles);
        missingImages = missingImages == null ? List.of() : List.copyOf(missingImages);
    }

    /** Every file of the bundle was found in the store. */
    public DesignVerification(UUID snapshotId, String expectedChecksum, String actualChecksum, boolean matching) {
        this(snapshotId, expectedChecksum, actualChecksum, matching, List.of(), List.of());
    }

    /** True when the store no longer holds a file or an image of the approved bundle. */
    public boolean anyMissing() {
        return !missingFiles.isEmpty() || !missingImages.isEmpty();
    }
}
