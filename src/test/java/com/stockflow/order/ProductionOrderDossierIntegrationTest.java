package com.stockflow.order;

import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.notification.internal.domain.Email;
import com.stockflow.order.internal.domain.LinePrintMethods;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.service.ProductionOrderDispatch;
import com.stockflow.order.internal.service.ProductionOrderDispatch.DossierFileKind;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * Tasks 3.1, 3.3 and 3.4 of the design-3d-print plan against the real database: a production order's line reads what
 * its design snapshot was approved to be printed with - the producer's declared methods refuse a line they cannot print,
 * the slip and the producer's e-mail state the method, layout, confirmed colours and inks - and the producer is handed
 * the whole dossier of the design, each file only when the design holds it and each checked against what was approved
 * before its link is issued; the coordinator gets the same dossier as one manifest of links.
 *
 * <p>Two designs: the fixtures' own, a print file alone (the shape of every demo snapshot), and a full one built here -
 * all four files of a bundle, a layout declaring two inks, an original image and a source file.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class ProductionOrderDossierIntegrationTest extends ProductionOrderDispatchFixtures {

    /** The test profile stores files on disk, which cannot sign a link: only the signing is stood in for. */
    @MockitoSpyBean FileTransfers files;
    @Autowired LinePrintMethods lineMethods;

    /** The keys of the full design's stored files, by role (and IMAGE, SOURCE). */
    private final Map<String, String> keys = new java.util.HashMap<>();

    @BeforeEach
    void signedLinksStandIn() {
        doAnswer(call -> new DownloadLink("https://storage.example/" + call.getArgument(0),
                Instant.now().plusSeconds(300))).when(files).downloadLink(anyString(), anyString());
        doAnswer(call -> new DownloadLink("https://storage.example/" + call.getArgument(0),
                Instant.now().plusSeconds(300))).when(files).viewLink(anyString());
    }

    // ---- 3.1: the producer's capability reads the snapshot's method ------------------------------------------------

    @Test
    @DisplayName("3.1: a line's print method is its snapshot's; a producer declaring only dry offset cannot make a "
            + "screen-printed line, one declaring screen can")
    void theCapabilityCheckReadsTheSnapshot() {
        assertThat(lineMethods.methodsOf(List.of(sku.snapshotId()))).containsExactly(Map.entry(sku.snapshotId(),
                "SCREEN"));

        Producer offsetOnly = producers.register(producerCode(), details(), Set.of(method("DRY_OFFSET")));
        UUID order = confirmedOrder();
        assertThatThrownBy(() -> productionOrders.drawUp(order, 1, offsetOnly.id(), coordinator))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCER_PRINT_METHOD_NOT_DECLARED));

        Producer screen = producers.register(producerCode(), details(), Set.of(method("SCREEN"), method("DRY_OFFSET")));
        ProductionOrder drafted = productionOrders.drawUp(order, 1, screen.id(), coordinator);
        assertThat(drafted.lines()).extracting(ProductionOrder.Line::sku).containsExactly(sku.sku());

        // Its producer stops declaring screen before it is sent: the send is refused, line by line.
        producers.update(screen.id(), screen.version(), details(), null, Set.of(method("DRY_OFFSET")));
        assertThatThrownBy(() -> productionOrders.send(drafted.id(), drafted.version(), coordinator))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCER_PRINT_METHOD_NOT_DECLARED));
    }

    // ---- 3.3: a design with its print file alone ------------------------------------------------------------------

    @Test
    @DisplayName("3.3: a design holding only its print file still goes out - its print stated, no other links")
    void aPrintFileAloneStillSends() throws Exception {
        ProductionOrder sent = sent(producer);

        String slip = slipText(sent.id());
        assertThat(slip).contains("In: In lụa, một mặt, 2 màu (2 bản/khung)").doesNotContain("Mực:", "Duyệt vượt");

        Email email = awaitMail(sent.code());
        assertThat(email.text()).contains("/print-files/" + sku.snapshotId() + "?expires=",
                "In: In lụa, một mặt, 2 màu (2 bản/khung)")
                .doesNotContain("/documents/", "/source-files/", "Lệnh sản xuất của", "Tệp nguồn của");

        ProductionOrderDispatch.Dossier dossier = dispatch.dossier(sent.id(), sent.lines().get(0).id());
        assertThat(dossier.files()).extracting(ProductionOrderDispatch.DossierFile::kind)
                .containsExactly(DossierFileKind.SLIP, DossierFileKind.PRINT_READY);
        assertThat(dossier.print().methodCode()).isEqualTo("SCREEN");
        assertThat(dossier.print().inks()).isEmpty();
        // Approved in no review round (as the demo's snapshots): the commitment is not recorded, nobody is named.
        assertThat(dossier.imageRights()).isNull();
        assertThat(slip).contains("Quyền sử dụng hình ảnh: chưa ghi nhận");
    }

    // ---- 3.3 and 3.4: a full design ---------------------------------------------------------------------------------

    @Test
    @DisplayName("3.3, 3.4: a full design - its inks on the slip and in the e-mail, a link to each of its files, each "
            + "opening after its check, and the dossier listing them all")
    void aFullDesignHandsOutItsWholeDossier() throws Exception {
        sku = issueFullSku();
        ProductionOrder sent = sent(producer);
        UUID snapshot = sku.snapshotId();

        String slip = slipText(sent.id());
        assertThat(slip).contains("In: In lụa, một mặt, 2 màu (2 bản/khung)",
                "Mực: Đỏ #D82C35 PMS 186 C; Trắng #FFFFFF");

        Email email = awaitMail(sent.code());
        assertThat(email.text()).contains("Mực: Đỏ #D82C35 PMS 186 C; Trắng #FFFFFF",
                "Lệnh sản xuất của " + sku.sku(), "File đặc tả của " + sku.sku(), "Ảnh xem trước của " + sku.sku(),
                "Tệp nguồn của " + sku.sku() + ", đúng như khách tải lên (logo.ai)", "(logo.png)");
        for (DesignArtifactRole role : List.of(DesignArtifactRole.PRODUCTION_INSTRUCTION,
                DesignArtifactRole.TECHNICAL_SPEC, DesignArtifactRole.CUSTOMER_PREVIEW)) {
            Link link = link(email.text(), "/documents/" + role.name());
            assertThat(dispatch.openDocument(sent.id(), snapshot, role, link.expires(), link.signature()).url())
                    .isEqualTo("https://storage.example/" + keys.get(role.name()));
        }
        Link source = link(email.text(), "/source-files/" + sourceFileId);
        assertThat(dispatch.openSourceFile(sent.id(), snapshot, sourceFileId, source.expires(), source.signature())
                .url()).isEqualTo("https://storage.example/" + keys.get("SOURCE"));
        Link print = link(email.text(), "/print-files/" + snapshot);
        assertThat(dispatch.openPrintFile(sent.id(), snapshot, print.expires(), print.signature()).url())
                .isEqualTo("https://storage.example/" + keys.get("PRINT_READY"));
        // A link is signed for its own route: the spec's link does not open the instruction.
        Link spec = link(email.text(), "/documents/TECHNICAL_SPEC");
        assertThatThrownBy(() -> dispatch.openDocument(sent.id(), snapshot, DesignArtifactRole.PRODUCTION_INSTRUCTION,
                spec.expires(), spec.signature()))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCTION_ORDER_LINK_INVALID));

        ProductionOrderDispatch.Dossier dossier = dispatch.dossier(sent.id(), sent.lines().get(0).id());
        assertThat(dossier.files()).extracting(ProductionOrderDispatch.DossierFile::kind).containsExactly(
                DossierFileKind.SLIP, DossierFileKind.PRINT_READY, DossierFileKind.PRODUCTION_INSTRUCTION,
                DossierFileKind.TECHNICAL_SPEC, DossierFileKind.CUSTOMER_PREVIEW, DossierFileKind.ORIGINAL_IMAGE,
                DossierFileKind.SOURCE_FILE);
        assertThat(dossier.files()).allSatisfy(file -> {
            assertThat(file.url()).startsWith("https://storage.example/");
            assertThat(file.checksum()).hasSize(64);
        });
        assertThat(dossier.print().inks()).extracting(ink -> ink.hex()).containsExactly("#D82C35", "#FFFFFF");
        assertThat(dossier.print().inks().get(1).white()).isTrue();
        // Owner item 4: the round that approved it names who vouched for its images, when, under which wording.
        assertThat(dossier.imageRights()).isNotNull();
        assertThat(dossier.imageRights().terms()).isEqualTo("IMAGE-RIGHTS/1");
        assertThat(dossier.imageRights().confirmedBy()).isEqualTo(submitterOf(snapshot));
        assertThat(dossier.imageRights().confirmedAt()).isNotNull();
        assertThat(slip).contains("(điều khoản IMAGE-RIGHTS/1)").doesNotContain("chưa ghi nhận");
    }

    private UUID submitterOf(UUID snapshot) {
        return jdbc.queryForObject("""
                SELECT r.submitted_by FROM design.design_review_round r
                  JOIN design.design_review_round_design rd ON rd.round_id = r.id
                  JOIN design.design_snapshot s ON s.draft_id = rd.draft_id
                 WHERE s.id = ?""", UUID.class, snapshot);
    }

    @Test
    @DisplayName("3.3, 3.4: a file of the dossier that no longer matches what was approved is never handed out - "
            + "neither by its producer's link nor in the coordinator's dossier")
    void aChangedFileIsRefusedEverywhere() throws Exception {
        sku = issueFullSku();
        ProductionOrder sent = sent(producer);
        Email email = awaitMail(sent.code());
        UUID snapshot = sku.snapshotId();

        tamper(keys.get("TECHNICAL_SPEC"), FileCategory.DESIGN_RENDER);
        Link spec = link(email.text(), "/documents/TECHNICAL_SPEC");
        assertThatThrownBy(() -> dispatch.openDocument(sent.id(), snapshot, DesignArtifactRole.TECHNICAL_SPEC,
                spec.expires(), spec.signature()))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRINT_FILE_MISMATCH));
        assertThatThrownBy(() -> dispatch.dossier(sent.id(), sent.lines().get(0).id()))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRINT_FILE_MISMATCH));

        tamper(keys.get("SOURCE"), FileCategory.DESIGN_RENDER);
        Link source = link(email.text(), "/source-files/" + sourceFileId);
        assertThatThrownBy(() -> dispatch.openSourceFile(sent.id(), snapshot, sourceFileId, source.expires(),
                source.signature()))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRINT_FILE_MISMATCH));
    }

    @Test
    @DisplayName("Owner item 6: a file the store no longer holds is left out of the dossier and named in missing, "
            + "never a 503; the producer's link to it answers 409 PRINT_FILE_MISSING")
    void aFileGoneFromTheStoreIsNamedNotAServerFault() throws Exception {
        sku = issueFullSku();
        ProductionOrder sent = sent(producer);
        Email email = awaitMail(sent.code());
        UUID snapshot = sku.snapshotId();

        storage.delete(slipKey(sent.id()));
        storage.delete(keys.get("TECHNICAL_SPEC"));
        storage.delete(keys.get("IMAGE"));
        storage.delete(keys.get("SOURCE"));

        ProductionOrderDispatch.Dossier dossier = dispatch.dossier(sent.id(), sent.lines().get(0).id());
        assertThat(dossier.files()).extracting(ProductionOrderDispatch.DossierFile::kind).containsExactly(
                DossierFileKind.PRINT_READY, DossierFileKind.PRODUCTION_INSTRUCTION, DossierFileKind.CUSTOMER_PREVIEW);
        assertThat(dossier.missing()).extracting(ProductionOrderDispatch.MissingFile::kind).containsExactly(
                DossierFileKind.SLIP, DossierFileKind.TECHNICAL_SPEC, DossierFileKind.ORIGINAL_IMAGE,
                DossierFileKind.SOURCE_FILE);
        assertThat(dossier.missing()).allSatisfy(gone -> assertThat(gone.reason()).isEqualTo("NOT_IN_STORAGE"));
        assertThat(dossier.missing().get(0).name()).endsWith(".pdf");
        assertThat(dossier.missing().get(1).name()).isNull();
        assertThat(dossier.missing().get(2).name()).isEqualTo("logo.png");
        assertThat(dossier.missing().get(3).name()).isEqualTo("logo.ai");

        Link spec = link(email.text(), "/documents/TECHNICAL_SPEC");
        assertThatThrownBy(() -> dispatch.openDocument(sent.id(), snapshot, DesignArtifactRole.TECHNICAL_SPEC,
                spec.expires(), spec.signature()))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRINT_FILE_MISSING));
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    private UUID sourceFileId;

    private static Producer.Details details() {
        return new Producer.Details("Xưởng in thử", "Chị Lan", "0909123456",
                "cap-" + UUID.randomUUID().toString().substring(0, 8) + "@xuong.example.vn", Producer.Channel.EMAIL, 14,
                null);
    }

    private UUID method(String code) {
        return jdbc.queryForObject("SELECT id FROM product.print_methods WHERE code = ?", UUID.class, code);
    }

    private String slipText(UUID productionOrderId) throws Exception {
        try (PDDocument doc = Loader.loadPDF(bytes(slipKey(productionOrderId)))) {
            return new PDFTextStripper().getText(doc).replaceAll("\\s+", " ");
        }
    }

    private record Stored(UUID id, String role, String key, String name, String contentType, int size,
                          String checksum) {
    }

    private Stored store(String role, String name, String contentType, byte[] bytes) throws Exception {
        // Stored as the PDF its bytes are; the manifest records the type the role has.
        StoredFile file = storage.store(FileCategory.DESIGN_RENDER, name, "application/pdf", bytes.length,
                new ByteArrayInputStream(bytes));
        keys.put(role, file.key());
        return new Stored(Identifiers.newId(), role, file.key(), name, contentType, bytes.length, sha256(bytes));
    }

    /**
     * A customer SKU on a design as an approval leaves it: the four files of a bundle, a layout declaring two inks, an
     * original image it places and a source file, screen printed on one side in two colours on two screens.
     */
    private IssuedSku issueFullSku() throws Exception {
        ReferenceRows.ProductRow product = tx.execute(s -> ReferenceRows.publishedProduct(entityManager));
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE product.products SET tax_class = 'STANDARD', kind = 'CUSTOMIZABLE' WHERE id = ?",
                product.productId()));
        List<Stored> bundle = new ArrayList<>();
        bundle.add(store("CUSTOMER_PREVIEW", "preview.png", "image/png", pdf("preview")));
        Stored print = store("PRINT_READY", "art.pdf", "application/pdf", pdf("print"));
        bundle.add(print);
        bundle.add(store("PRODUCTION_INSTRUCTION", "production-instruction.pdf", "application/pdf", pdf("sheet")));
        bundle.add(store("TECHNICAL_SPEC", "spec.pdf", "application/pdf", pdf("spec")));
        Stored image = store("IMAGE", "logo.png", "image/png", pdf("image"));
        Stored source = store("SOURCE", "logo.ai", "application/pdf", pdf("source"));
        sourceFileId = source.id();
        String document = "{\"schemaVersion\":2,\"print\":{\"methodCode\":\"SCREEN\",\"layout\":\"ONE_SIDE\","
                + "\"inks\":[{\"hex\":\"#D82C35\",\"name\":\"Đỏ\",\"ref\":\"PMS 186 C\",\"spot\":true},"
                + "{\"hex\":\"#FFFFFF\",\"name\":\"Trắng\",\"white\":true}]},\"surfaces\":{}}";
        String documentChecksum = sha256(document.getBytes(StandardCharsets.UTF_8));
        StringBuilder lines = new StringBuilder();
        StringBuilder manifest = new StringBuilder("[");
        for (Stored f : bundle) {   // by role name, as the snapshot's checksum reads them
            lines.append(f.role()).append(':').append(f.id()).append(':').append(f.checksum()).append('\n');
            manifest.append(manifest.length() > 1 ? "," : "").append("""
                    {"artifactId": "%s", "role": "%s", "storageKey": "%s", "originalName": "%s",
                     "contentType": "%s", "sizeBytes": %d, "checksum": "%s"}"""
                    .formatted(f.id(), f.role(), f.key(), f.name(), f.contentType(), f.size(), f.checksum()));
        }
        lines.append("DESIGN_DOCUMENT:").append(documentChecksum).append('\n');
        lines.append("DESIGN_ASSET:").append(image.id()).append(':').append(image.checksum()).append('\n');
        String checksum = sha256(lines.toString().getBytes(StandardCharsets.US_ASCII));
        String assets = """
                [{"assetId": "%s", "storageKey": "%s", "originalName": "logo.png", "contentType": "image/png",
                  "sizeBytes": %d, "checksum": "%s", "widthPx": 100, "heightPx": 100}]"""
                .formatted(image.id(), image.key(), image.size(), image.checksum());
        String sources = """
                [{"sourceFileId": "%s", "assetId": "%s", "format": "AI", "storageKey": "%s",
                  "originalName": "logo.ai", "contentType": "application/pdf", "sizeBytes": %d, "checksum": "%s"}]"""
                .formatted(source.id(), image.id(), source.key(), source.size(), source.checksum());
        UUID draft = Identifiers.newId();
        UUID snapshot = Identifiers.newId();
        UUID reviewer = tx.execute(s -> ReferenceRows.user(entityManager));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts,
                        project_id)
                    VALUES (?, ?, ?, 'DRAFT', NOW(), '{}'::jsonb, ?)""",
                    draft, customerId, product.productId(), ReferenceRows.designProject(jdbc, customerId));
            for (Stored f : bundle) {
                jdbc.update("""
                        INSERT INTO design.design_artifact (id, draft_id, storage_key, original_name, content_type,
                            size_bytes, stored_at, checksum, created_at, artifact_role)
                        VALUES (?, ?, ?, ?, ?, ?, NOW(), ?, NOW(), ?)""",
                        f.id(), draft, f.key(), f.name(), f.contentType(), f.size(), f.checksum(), f.role());
            }
            jdbc.update("""
                    INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at,
                        artifact_manifest, artifact_id, confirmed_by, reviewed_by, spec, document, document_checksum,
                        assets, template, source_files%s)
                    VALUES (?, ?, ?, ?, NOW(), NOW(), ?::jsonb, ?, ?, ?, 'Logo, 2 colours', ?, ?, ?::jsonb,
                        '{}'::jsonb, ?::jsonb%s)"""
                    .formatted(com.stockflow.support.ApprovedPrint.COLUMNS, com.stockflow.support.ApprovedPrint.VALUES),
                    snapshot, draft, checksum, print.key(), manifest.append("]").toString(), print.id(), reviewer,
                    reviewer, document, documentChecksum, assets, sources);
            // The round it was approved in, decided at the snapshot's own moment (one NOW() per transaction), as the
            // approval writes them.
            UUID round = Identifiers.newId();
            jdbc.update("""
                    INSERT INTO design.design_review_round (id, project_id, submitted_by, submitted_at, closed_at,
                        version, created_at, image_rights_terms)
                    SELECT ?, d.project_id, ?, NOW() - interval '1 hour', NOW(), 0, NOW(), 'IMAGE-RIGHTS/1'
                      FROM design.design_draft d WHERE d.id = ?""", round, reviewer, draft);
            jdbc.update("""
                    INSERT INTO design.design_review_round_design (round_id, draft_id, outcome, decided_at,
                        sales_outcome, sales_decided_at, sales_decided_by)
                    VALUES (?, ?, 'APPROVED', NOW(), 'FORWARDED', NOW() - interval '30 minutes', ?)""",
                    round, draft, reviewer);
        });
        return tx.execute(s -> {
            UUID variant = Identifiers.newId();
            String code = product.sku() + "-F" + variant.toString().substring(24, 28).toUpperCase(Locale.ROOT);
            jdbc.update("""
                    INSERT INTO product.customer_skus (id, product_id, variant_id, customer_id, design_snapshot_id, sku,
                        name, status, version, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'Printed cup', 'ACTIVE', 0, NOW())""",
                    variant, product.productId(), product.variantId(), customerId, snapshot, code);
            // Born with its plate set, as the approval writes it (SOAT-THIET-KE #3).
            com.stockflow.support.PlateSetRows.forSku(jdbc, variant);
            UUID item = com.stockflow.support.CartonRows.item(jdbc, code);
            UUID carton = Identifiers.newId();
            jdbc.update("""
                    INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor,
                        weight_kg, length_cm, width_cm, height_cm, active, version, created_at)
                    VALUES (?, (select variant_id from inventory.inventory_items where id = ?), 'CARTON', ?, 4.2, 60, 40, 35, TRUE, 0, NOW())""",
                    carton, item, PER_CARTON);
            return new IssuedSku(code, snapshot, checksum, carton, print.key());
        });
    }

    private static byte[] pdf(String what) {
        return ("%PDF-1.4\n% " + what + " " + UUID.randomUUID()).getBytes(StandardCharsets.US_ASCII);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
