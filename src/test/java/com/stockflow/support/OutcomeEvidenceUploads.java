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
 * 5; delivery round P5): a delivery record and every correction take files the browser uploaded straight to the object
 * store. The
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
     * Readies a JSON body sent to {@code .../delivery-outcome} or {@code .../delivery-outcome-correction}:
     * <ul>
     *   <li>a correction gets one evidence upload, as before;</li>
     *   <li>a delivery outcome in the body of before ({@code outcome} DELIVERED or DELIVERY_FAILED, with
     *       {@code failureReason} and {@code note}) is entered on the driver's behalf in the body of P5 - the shipment's
     *       version read from the database, one proof of delivery or one failure photo, and for REFUSED every carton
     *       on the vehicle refused (WRONG_ITEM) with a photo - so the flows these tests walk keep recording outcomes
     *       the one way there is now. {@code deliveredAt} is dropped (the record is dated when it is entered); LOST
     *       and DAMAGED are passed on as they are, and refused (tests record them with
     *       {@code failure-reason-correction} after an OTHER).</li>
     * </ul>
     * Every other request, a body in the form of P5 ({@code result}) and {@code RETURNED} are left as they are.
     */
    public static RequestPostProcessor attached() {
        return request -> {
            String uri = request.getRequestURI();
            boolean outcome = uri.endsWith("/delivery-outcome");
            boolean correction = uri.endsWith("/delivery-outcome-correction");
            String body = request.getContentAsByteArray() == null ? ""
                    : new String(request.getContentAsByteArray(), StandardCharsets.UTF_8).strip();
            if ((!outcome && !correction) || !body.startsWith("{") || body.length() < 3
                    || body.contains("evidenceUploadIds") || body.contains("\"result\"")) {
                return request;
            }
            String compact = body.replace(" ", "");
            if (outcome && (compact.contains("\"outcome\":\"DELIVERED\"")
                    || compact.contains("\"outcome\":\"DELIVERY_FAILED\""))) {
                request.setContent(onBehalf(request, uri, body).getBytes(StandardCharsets.UTF_8));
                return request;
            }
            if (outcome) {
                return request;
            }
            request.setContent(corrected(request, uri, body).getBytes(StandardCharsets.UTF_8));
            return request;
        };
    }

    /**
     * A correction in the body of before ({@code outcome} DELIVERED or DELIVERY_FAILED, {@code failureReason},
     * {@code note}, {@code reason}) in the body of P6: the shipment's version read from the database, one evidence
     * upload, the note as {@code failureNote}, and for REFUSED every carton on the vehicle refused (WRONG_ITEM) with a
     * photo. {@code deliveredAt} is dropped: a correction is dated by the delivery it stands for.
     */
    private static String corrected(jakarta.servlet.http.HttpServletRequest request, String uri, String body) {
        try {
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            var old = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(body);
            String[] parts = uri.split("/");
            UUID shipment = UUID.fromString(parts[parts.length - 2]);
            var jdbc = org.springframework.web.context.support.WebApplicationContextUtils
                    .getRequiredWebApplicationContext(request.getServletContext())
                    .getBean(org.springframework.jdbc.core.JdbcTemplate.class);
            var made = old.deepCopy();
            if (!made.has("version")) {
                Long version = jdbc.query("SELECT version FROM fulfillment.shipment WHERE id = ?",
                        rs -> rs.next() ? rs.getLong(1) : null, shipment);
                made.put("version", version == null ? 0 : version);
            }
            if (made.has("note")) {
                made.set("failureNote", made.remove("note"));
            }
            made.remove("deliveredAt");
            made.putArray("evidenceUploadIds").add(UUID.randomUUID().toString());
            if ("REFUSED".equals(old.path("failureReason").asText()) && !made.has("cartons")) {
                refuseEvery(made, jdbc, shipment);
            }
            return made.toString();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void refuseEvery(com.fasterxml.jackson.databind.node.ObjectNode made,
                                    org.springframework.jdbc.core.JdbcTemplate jdbc, UUID shipment) {
        var cartons = made.putArray("cartons");
        jdbc.queryForList("""
                SELECT p.id FROM fulfillment.package p
                  JOIN fulfillment.shipment s ON s.id = p.shipment_id
                  LEFT JOIN fulfillment.dispatch_load l ON l.id = s.load_id
                 WHERE p.shipment_id = ? AND p.status IN ('SEALED', 'LABELED')
                   AND (l.load_plan_vehicle_id IS NULL OR EXISTS (SELECT 1 FROM fulfillment.load_placement lp
                         WHERE lp.package_id = p.id AND lp.load_plan_vehicle_id = l.load_plan_vehicle_id))
                 ORDER BY p.package_no""", UUID.class, shipment).forEach(id -> {
            var carton = cartons.addObject();
            carton.put("packageId", id.toString());
            carton.put("outcome", "REFUSED");
            carton.put("refusalReason", "WRONG_ITEM");
            carton.putArray("photoUploadIds").add(UUID.randomUUID().toString());
        });
    }

    /** The body of before, as the warehouse manager enters it on the driver's behalf since P5. */
    private static String onBehalf(jakarta.servlet.http.HttpServletRequest request, String uri, String body) {
        try {
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            var old = json.readTree(body);
            String[] parts = uri.split("/");
            UUID shipment = UUID.fromString(parts[parts.length - 2]);
            var jdbc = org.springframework.web.context.support.WebApplicationContextUtils
                    .getRequiredWebApplicationContext(request.getServletContext())
                    .getBean(org.springframework.jdbc.core.JdbcTemplate.class);
            Long version = jdbc.query("SELECT version FROM fulfillment.shipment WHERE id = ?",
                    rs -> rs.next() ? rs.getLong(1) : null, shipment);
            var made = json.createObjectNode();
            made.put("version", version == null ? 0 : version);
            made.put("onBehalfNote", "Nhập thay từ biên bản giấy (test)");
            if ("DELIVERED".equals(old.path("outcome").asText())) {
                made.put("result", "DELIVERED");
                made.putArray("podUploadIds").add(UUID.randomUUID().toString());
                return made.toString();
            }
            made.put("result", "FAILED");
            if (old.hasNonNull("failureReason")) {
                made.put("failureReason", old.path("failureReason").asText());
            }
            if (old.hasNonNull("note")) {
                made.put("failureNote", old.path("note").asText());
            }
            made.putArray("evidenceUploadIds").add(UUID.randomUUID().toString());
            if ("REFUSED".equals(old.path("failureReason").asText())) {
                var cartons = made.putArray("cartons");
                jdbc.queryForList("""
                        SELECT p.id FROM fulfillment.package p
                          JOIN fulfillment.shipment s ON s.id = p.shipment_id
                          LEFT JOIN fulfillment.dispatch_load l ON l.id = s.load_id
                         WHERE p.shipment_id = ? AND p.status IN ('SEALED', 'LABELED')
                           AND (l.load_plan_vehicle_id IS NULL OR EXISTS (SELECT 1 FROM fulfillment.load_placement lp
                                 WHERE lp.package_id = p.id AND lp.load_plan_vehicle_id = l.load_plan_vehicle_id))
                         ORDER BY p.package_no""", UUID.class, shipment).forEach(id -> {
                    var carton = cartons.addObject();
                    carton.put("packageId", id.toString());
                    carton.put("outcome", "REFUSED");
                    carton.put("refusalReason", "WRONG_ITEM");
                    carton.putArray("photoUploadIds").add(UUID.randomUUID().toString());
                });
            }
            return made.toString();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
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
