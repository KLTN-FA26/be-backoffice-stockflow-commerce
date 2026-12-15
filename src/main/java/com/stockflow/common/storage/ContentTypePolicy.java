package com.stockflow.common.storage;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Locale;

/**
 * Decides whether a file may be stored at all.
 *
 * <h2>Why the declared content type is not trusted</h2>
 *
 * <p>{@code Content-Type} on an upload is chosen by the client. A file can claim to be
 * {@code image/png} and contain anything at all. So the check has two parts, and both are needed:
 * the declared type must be in the category's allow-list, <b>and</b> the first bytes of the file
 * must actually look like that type. Checking only the header lets an executable through under a
 * PNG label; checking only the bytes lets a valid PNG into a category that does not accept
 * images.</p>
 *
 * <p>Magic-number checking here is deliberately shallow — it is a sanity check, not virus scanning,
 * and it is not represented as one. A file that reaches storage is still untrusted content; it must
 * never be served from the application's own origin, which is why uploads live in object storage
 * behind a separate host.</p>
 */
public final class ContentTypePolicy {

    private ContentTypePolicy() {
    }

    /**
     * @param declaredType the client-supplied content type
     * @param head         the first bytes of the file; at least 12 are needed for a useful check
     * @throws BusinessException 415 if the type is not accepted, 413 if the file is too large
     */
    public static void check(FileCategory category, String declaredType, long sizeBytes, byte[] head) {
        if (sizeBytes > category.maxBytes()) {
            throw new BusinessException(ErrorCode.PAYLOAD_TOO_LARGE,
                    "%s files may be at most %d MB, got %d MB".formatted(
                            category, category.maxBytes() / (1024 * 1024),
                            sizeBytes / (1024 * 1024)))
                    .localized("refusal.upload.tooLarge", category.maxBytes() / (1024 * 1024));
        }
        if (sizeBytes == 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The uploaded file is empty").localized("refusal.upload.empty");
        }

        String normalised = normalise(declaredType);
        if (!category.allowedContentTypes().contains(normalised)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE,
                    "%s does not accept %s. Accepted: %s".formatted(
                            category, normalised, String.join(", ", category.allowedContentTypes())))
                    .localized("refusal.upload.type", String.join(", ", category.allowedContentTypes()));
        }
        if (!looksLike(normalised, head)) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE,
                    "The file contents do not match the declared type " + normalised)
                    .localized("refusal.upload.contentMismatch");
        }
    }

    /** Strips any {@code ; charset=...} and lowercases, so {@code IMAGE/PNG} matches. */
    public static String normalise(String declaredType) {
        if (declaredType == null || declaredType.isBlank()) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_MEDIA_TYPE,
                    "The upload declared no content type").localized("refusal.upload.noType");
        }
        int semicolon = declaredType.indexOf(';');
        String base = semicolon < 0 ? declaredType : declaredType.substring(0, semicolon);
        return base.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Shallow magic-number check.
     *
     * <p>Returns true for types with no distinctive signature (CSV, plain text) rather than
     * rejecting them — those carry no executable payload, and demanding a signature they do not
     * have would reject every valid file.</p>
     */
    static boolean looksLike(String contentType, byte[] head) {
        if (head == null || head.length < 4) {
            // Too small to identify. Only reachable for a file of a few bytes, which the size
            // check above has already accepted; let it through rather than reject on no evidence.
            return true;
        }
        return switch (contentType) {
            case "image/jpeg" -> startsWith(head, 0xFF, 0xD8, 0xFF);
            case "image/png" -> startsWith(head, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A);
            case "image/webp" -> startsWith(head, 0x52, 0x49, 0x46, 0x46)      // "RIFF"
                    && head.length >= 12
                    && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P';
            case "application/pdf" -> startsWith(head, 0x25, 0x50, 0x44, 0x46); // "%PDF"
            // ISO base media files (MP4, QuickTime) open with a box whose type, at bytes 4-7, is "ftyp".
            case "video/mp4", "video/quicktime" -> head.length >= 8
                    && head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p';
            // glTF binary: the magic "glTF", then the container version as a little-endian uint32 - only 2 exists.
            case "model/gltf-binary" -> head.length >= 8 && startsWith(head, 0x67, 0x6C, 0x54, 0x46)
                    && head[4] == 2 && head[5] == 0 && head[6] == 0 && head[7] == 0;
            // WebM is Matroska: the EBML header's id.
            case "video/webm" -> startsWith(head, 0x1A, 0x45, 0xDF, 0xA3);
            // Both modern Office formats are ZIP containers.
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                 "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" ->
                    startsWith(head, 0x50, 0x4B, 0x03, 0x04)
                            || startsWith(head, 0x50, 0x4B, 0x05, 0x06);
            // Design source files (FileCategory.DESIGN_SOURCE). PostScript opens with "%!PS"; an EPS with a TIFF preview
            // opens with the DOS EPS binary header instead. An Illustrator file is a PDF (since CS) or PostScript inside.
            case "application/postscript" -> startsWith(head, 0x25, 0x21, 0x50, 0x53)
                    || startsWith(head, 0xC5, 0xD0, 0xD3, 0xC6);
            case "application/illustrator" -> startsWith(head, 0x25, 0x50, 0x44, 0x46)
                    || startsWith(head, 0x25, 0x21, 0x50, 0x53);
            // XML text: markup first, after an optional UTF-8 byte order mark and white space.
            case "image/svg+xml" -> firstMarkup(head);
            // CorelDRAW: a RIFF container up to X3, a ZIP container since X4.
            case "application/vnd.corel-draw" -> startsWith(head, 0x52, 0x49, 0x46, 0x46)
                    || startsWith(head, 0x50, 0x4B, 0x03, 0x04);
            // No signature exists for these, and that is not a reason to reject them.
            case "text/csv", "text/plain" -> true;
            default -> true;
        };
    }

    /** Whether the first character after a UTF-8 byte order mark and white space is {@code <}. */
    private static boolean firstMarkup(byte[] head) {
        int i = startsWith(head, 0xEF, 0xBB, 0xBF) ? 3 : 0;
        while (i < head.length && (head[i] == ' ' || head[i] == '\t' || head[i] == '\r' || head[i] == '\n')) {
            i++;
        }
        // Sixteen bytes of white space say nothing either way; the design module reads further.
        return i == head.length || head[i] == '<';
    }

    private static boolean startsWith(byte[] head, int... signature) {
        if (head.length < signature.length) {
            return false;
        }
        for (int i = 0; i < signature.length; i++) {
            if ((head[i] & 0xFF) != signature[i]) {
                return false;
            }
        }
        return true;
    }
}
