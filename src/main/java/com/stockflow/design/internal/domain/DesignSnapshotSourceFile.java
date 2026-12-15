package com.stockflow.design.internal.domain;

import java.util.UUID;

/**
 * A source file of an approved design, as its snapshot froze it ({@code design_snapshot.source_files}; task 4.3): the
 * stored file and its checksum, as {@link DesignSnapshotAsset} keeps an image, so the file handed to a producer can be
 * checked against the store. Not part of the snapshot's checksum: the press prints the stamped print file, and a
 * source file is the original the producer separates colours from - each is checked against its own checksum where it
 * is handed out.
 *
 * @param assetId the design image drawn from this file, or null
 */
public record DesignSnapshotSourceFile(UUID sourceFileId, UUID assetId, SourceFileFormat format, String storageKey,
                                       String originalName, String contentType, long sizeBytes, String checksum) {
}
