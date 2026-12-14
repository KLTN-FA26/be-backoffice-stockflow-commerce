package com.stockflow.design.api;

import java.util.List;
import java.util.UUID;
/** Cross-module verification of customer-confirmed, immutable design content. */
public interface DesignService {

    /**
     * Resolves only a customer-owned confirmed snapshot, from the database alone: ownership, the
     * confirmation and the recorded manifest. The stored files are checked where they are used
     * ({@link #verifyForFulfillment}, {@link #fulfillmentDownload}, {@link #verifyForPrinting}), so
     * a checkout never waits on the object store.
     */
    ConfirmedDesign verifySnapshot(UUID snapshotId, UUID customerId);
    ConfirmedDesign verifySnapshotForSku(UUID snapshotId, UUID customerId, String sku);

    /**
     * Every stored file of the bundle against the checksum frozen on the order (BR-DSG-003), from the
     * store's recorded SHA-256 - no download unless an object predates it.
     */
    DesignVerification verifyForFulfillment(UUID snapshotId, String expectedChecksum);

    /**
     * {@link #verifyForFulfillment}, re-reading and re-hashing every byte: the last gate before a
     * production order is printed (BR-PRD-02). Costs a full download of the bundle; use it once.
     */
    DesignVerification verifyForPrinting(UUID snapshotId, String expectedChecksum);

    /**
     * A short-lived link to one file of the bundle, after checking that file and the bundle's checksum:
     * {@code CONFLICT} when either changed, {@code PRINT_FILE_MISSING} when the store no longer holds the file (as for
     * {@link #assetDownload} and {@link #sourceFileDownload}); {@code STORAGE_ERROR} only when the store cannot be
     * reached.
     */
    FulfillmentArtifact fulfillmentDownload(UUID snapshotId, String expectedChecksum, DesignArtifactRole role);

    /**
     * The customer's original images the confirmed layout places, from the database alone, by asset id. None for a
     * snapshot of the staff workflow or one confirmed before images were frozen with the layout.
     */
    List<ConfirmedAsset> confirmedAssets(UUID snapshotId);

    /**
     * A short-lived link to one of {@link #confirmedAssets}, after checking that image and the bundle's checksum as
     * {@link #fulfillmentDownload} checks a file: {@code CONFLICT} when either changed, {@code PRINT_FILE_MISSING} when
     * the store no longer holds it, {@code NOT_FOUND} when the design places no such image.
     */
    FulfillmentAsset assetDownload(UUID snapshotId, String expectedChecksum, UUID assetId);

    /**
     * The source files a confirmed design froze at approval (task 4.3), from the database alone, by id. None for a
     * snapshot of the staff workflow, one approved before source files were kept, or a design with none attached.
     */
    List<ConfirmedSourceFile> confirmedSourceFiles(UUID snapshotId);

    /**
     * The roles of the files a confirmed bundle lists, from the database alone, in no promised order: what a link may
     * be made to (task 3.3). A legacy snapshot is one file, the print file; a demo snapshot's manifest names only that
     * one too (whether the store holds it is not asked here: the demo seed uploads no files).
     */
    List<DesignArtifactRole> confirmedRoles(UUID snapshotId);

    /**
     * A short-lived link to one of {@link #confirmedSourceFiles}, after checking it as {@link #assetDownload} checks an
     * image: the order's checksum is the snapshot's, the recorded snapshot still adds up to it, and the store's digest
     * of the original is the one frozen at approval - {@code CONFLICT} when any of them changed,
     * {@code PRINT_FILE_MISSING} when the store no longer holds it, {@code NOT_FOUND} when the design froze no such
     * file. Saved under the name the customer uploaded it with.
     */
    FulfillmentSourceFile sourceFileDownload(UUID snapshotId, String expectedChecksum, UUID sourceFileId);

}
