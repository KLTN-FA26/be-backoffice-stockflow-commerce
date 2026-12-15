package com.stockflow.common.storage;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Refuses a plain ZIP archive renamed {@code .cdr} (design source files, task 4.3). A CorelDRAW file is a RIFF container
 * up to X3 - its form type, "CDR" plus a version, is checked from the first bytes - and a ZIP container since X4, whose
 * four-byte signature says only "some ZIP": a {@code .zip} of anything, renamed, passes it. So a ZIP-shaped CorelDRAW
 * file must also hold the drawing's own stream, under one of the names CorelDRAW writes it at:
 * {@code content/riffData.cdr} (X4, the RIFF document wrapped as it was) or {@code content/root.dat} (X5 on). Those
 * are exactly the two names the open-source CorelDRAW importer (libcdr, LibreOffice's) opens a ZIP-shaped file by:
 * {@code CDRDocument::isSupported} and {@code CDRDocument::parse} ask the structured input for
 * {@code "content/riffData.cdr"}, then {@code "content/root.dat"}, and support nothing else
 * (https://github.com/LibreOffice/libcdr/blob/master/src/lib/CDRDocument.cpp, read 2026-12-14). A file no importer
 * can open is no source file for the producer either. No CorelDRAW-written file was available to test against here,
 * so the list is the importer's, not a measurement.
 *
 * <p>Bounded: only the archive's central directory is read ({@link ZipFile} reads that and nothing else until asked),
 * never an entry's content, over a file the category already capped at 50 MB; an archive listing more entries than any
 * drawing has is refused rather than walked. An archive that does not parse is refused as not a CorelDRAW file - it
 * could not be opened by the producer either.</p>
 */
final class CorelDrawContainerPolicy {

    private static final String CORELDRAW = "application/vnd.corel-draw";
    private static final Set<String> DRAWING_STREAMS = Set.of("content/riffData.cdr", "content/root.dat");
    /** Far more entries than a drawing's pages, previews and embedded bitmaps make. */
    static final int MAX_ENTRIES = 10_000;

    private CorelDrawContainerPolicy() {
    }

    static void check(String contentType, Path file) {
        if (!CORELDRAW.equals(ContentTypePolicy.normalise(contentType)) || !isZip(file)) {
            return;
        }
        try (ZipFile zip = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            int read = 0;
            while (entries.hasMoreElements()) {
                if (++read > MAX_ENTRIES) {
                    refuse("The archive lists more entries than a CorelDRAW drawing has");
                }
                if (DRAWING_STREAMS.contains(entries.nextElement().getName())) {
                    return;
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            if (unreadable instanceof BusinessException refused) {
                throw refused;
            }
            refuse("The file is not a readable CorelDRAW archive");
        }
        refuse("The file is a ZIP archive without a CorelDRAW drawing in it");
    }

    private static boolean isZip(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] head = in.readNBytes(4);
            return head.length == 4 && head[0] == 0x50 && head[1] == 0x4B && head[2] == 0x03 && head[3] == 0x04;
        } catch (IOException unreadable) {
            throw new StorageException("Could not read the buffered upload", unreadable);
        }
    }

    private static void refuse(String reason) {
        throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE, reason)
                .localized("refusal.upload.contentMismatch");
    }
}
