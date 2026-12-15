package com.stockflow.design.api;

import java.util.UUID;

/**
 * A source file of a confirmed design - the vector original of the customer's artwork (AI, PDF, EPS, SVG or CDR) - as
 * its snapshot froze it at approval (task 4.3). Not covered by the bundle's checksum: the press prints the print file,
 * and the producer separates colours from this original, which carries its own checksum to be checked against the
 * store when it is handed out. No storage key and no link cross the module boundary.
 *
 * @param format  AI, PDF, EPS, SVG or CDR
 * @param assetId the design image drawn from this file ({@link ConfirmedAsset#assetId}), or null
 */
public record ConfirmedSourceFile(UUID sourceFileId, UUID assetId, String format, String originalName,
                                  String contentType, long sizeBytes, String checksum) { }
