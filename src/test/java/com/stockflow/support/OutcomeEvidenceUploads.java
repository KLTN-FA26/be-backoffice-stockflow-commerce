package com.stockflow.support;

import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.StagedUploads;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

/**
 * Evidence for the delivery outcomes an integration test records (decision 2026-12-04, kltn-docs 09 §4.3 steps 2 and
 * 5): a DELIVERED outcome and every correction take 1-5 files the browser uploaded straight to the object store. The
 * tests run on local storage, which has no URL a browser could PUT to, so a spied {@link StagedUploads} answers any
 * upload id with a real one-page PDF that goes through {@link FileTransfers} - checked, stored and adopted like a
 * browser's - and {@link #attached()} adds one upload id to the request body where the endpoint needs it.
 */
public final class OutcomeEvidenceUploads {

    private static final byte[] PDF = onePagePdf();

    private OutcomeEvidenceUploads() {
    }

    /** Every accepted upload of the documents category is a stored one-page PDF. */
    public static void acceptAsPdf(StagedUploads staged, FileTransfers transfers) {
        doAnswer(call -> {
            List<UUID> ids = call.getArgument(2);
            List<FileUpload> files = ids.stream().map(id -> new FileUpload("bien-ban-" + id + ".pdf",
                    "application/pdf", PDF.length, new ByteArrayInputStream(PDF))).toList();
            return transfers.prepare(FileCategory.DOCUMENT, files);
        }).when(staged).accept(eq(FileCategory.DOCUMENT), any(), any());
    }

    /**
     * Adds one evidence upload to a JSON body sent to {@code .../delivery-outcome} with DELIVERED, or to
     * {@code .../delivery-outcome-correction}; leaves every other request, and a body that names its evidence, as it is.
     */
    public static RequestPostProcessor attached() {
        return request -> {
            String uri = request.getRequestURI();
            boolean outcome = uri.endsWith("/delivery-outcome");
            boolean correction = uri.endsWith("/delivery-outcome-correction");
            String body = request.getContentAsByteArray() == null ? ""
                    : new String(request.getContentAsByteArray(), StandardCharsets.UTF_8).strip();
            if ((!outcome && !correction) || !body.startsWith("{") || body.length() < 3
                    || body.contains("evidenceUploadIds")
                    || (outcome && !body.replace(" ", "").contains("\"outcome\":\"DELIVERED\""))) {
                return request;
            }
            String proved = "{\"evidenceUploadIds\":[\"" + UUID.randomUUID() + "\"]," + body.substring(1);
            request.setContent(proved.getBytes(StandardCharsets.UTF_8));
            return request;
        };
    }

    private static byte[] onePagePdf() {
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument(); var out = new ByteArrayOutputStream()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            document.save(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
