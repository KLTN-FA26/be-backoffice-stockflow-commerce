package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.UploadInspection;
import com.stockflow.design.api.ConfirmedSourceFile;
import com.stockflow.design.api.DesignService;
import com.stockflow.design.internal.domain.PrintArtwork;
import com.stockflow.design.internal.domain.PrintSurface;
import com.stockflow.inventory.api.UomConversionDraft;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.product.api.CreateProductCommand;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.TaxClass;
import com.stockflow.product.internal.service.ProductVariantService;
import com.stockflow.support.SalesForwarding;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TemplateModelFiles;
import jakarta.persistence.EntityManager;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A design's source files over HTTP (task 4.3): the owner attaches AI, PDF, EPS, SVG or CDR originals to a draft -
 * recognised by extension and bytes, stored under the type of their format whatever the browser said, retried safely
 * with a key - and whoever reads the design lists and downloads them; once the design waits for review it takes no
 * more, and its approval freezes the list in the snapshot, which a revision carries on.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@AutoConfigureMockMvc
class DesignSourceFileIntegrationTest {

    @Autowired MockMvc mvc;

    @Autowired com.stockflow.design.internal.service.DesignSalesReviewService salesReviews;
    @Autowired ProductService products;
    @Autowired ProductVariantService variants;
    @Autowired PrintConfigs printConfigs;
    @Autowired UomConversionService units;
    @Autowired DesignService designs;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @MockitoBean UploadInspection inspection;
    @MockitoBean CurrentUserProvider users;
    /** The test profile stores files on disk, which cannot sign a link: only the signing is stood in for. */
    @MockitoSpyBean FileTransfers files;

    private static final String TEMPLATE = "{\"code\":\"CUP12-BODY\",\"name\":\"Ly 12oz\","
            + "\"allowedFileFormats\":[\"image/png\"],\"maxFileSizeMb\":20,\"model\":{\"kind\":\"parametric-cup\","
            + "\"topDiameterMm\":90,\"bottomDiameterMm\":60,\"heightMm\":110,\"rimMm\":3,"
            + "\"bandTopOffsetMm\":6,\"bandBottomOffsetMm\":8,\"material\":\"paper-white\"},\"printAreas\":[{"
            + "\"code\":\"BODY\",\"name\":\"Thân ly\"}]}";
    private static final byte[] CDR = "RIFF\u0010\u0000\u0000\u0000CDRAvrsn-corel-draw-x3"
            .getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] SVG = ("<?xml version=\"1.0\"?>\n<svg xmlns=\"http://www.w3.org/2000/svg\" "
            + "viewBox=\"0 0 10 10\"><rect width=\"10\" height=\"10\" fill=\"#E30613\"/></svg>")
            .getBytes(StandardCharsets.UTF_8);

    private UUID staff;
    private UUID coordinator;
    private UUID owner;
    private String project;
    private String design;
    private String logo;
    private String checksum;

    @BeforeEach
    void aDraftWithItsFilesRendered() throws Exception {
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        coordinator = tx.execute(s -> ReferenceRows.user(entityManager));
        as(staff, false);
        String code = "SRC-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        UUID productId = products.create(new CreateProductCommand(code, "Ly giấy 12oz", null,
                "Ly", null, TaxClass.STANDARD, List.of())).productId();
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE product.products SET status = 'PUBLISHED', published_at = NOW() WHERE id = ?", productId);
            jdbc.update("UPDATE product.variants SET status = 'PUBLISHED', published_at = NOW(), published_by = 'qa' "
                    + "WHERE product_id = ?", productId);
        });
        var variant = variants.list(productId, 0, 1).items().getFirst();
        // Screen printing takes no bleed in the starting matrix (V20270421000200); this variant keeps the 3 mm the tests'
        // print files are drawn with (task 4.6, N2).
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO product.print_variant_rules (id, variant_id, "
                + "print_method_id, print_layout, allowed, frame_width_mm, safe_top_mm, safe_bottom_mm, safe_side_mm, "
                + "bleed_mm, reason, created_by) SELECT ?, ?, id, 'ONE_SIDE', TRUE, 60, 3, 3, 3, 3, 'test', 'test' "
                + "FROM product.print_methods WHERE code = 'SCREEN'", UUID.randomUUID(), variant.id()));
        String sku = variant.sku();
        String base = "/api/v1/products/" + productId + "/variants/" + variant.id() + "/customization-templates";
        JsonNode template = data(mvc.perform(TemplateModelFiles.create(base, TEMPLATE)).andExpect(status().isCreated()));
        String templateId = template.get("templateId").asText();
        mvc.perform(post(base + "/" + templateId + "/activation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + template.get("version") + "}")).andExpect(status().isOk());
        var config = printConfigs.byId(UUID.fromString(templateId)).orElseThrow();
        PrintSurface surface = PrintSurface.of(config.model(), config.printAreas().get(0),
                // The cup is printed by screen, whose tapered-cup artwork is a rectangle (V20270421000200).
                PrintArtwork.RECT_MEDIAN);
        units.add(new Sku(sku), new UomConversionDraft("CARTON", 50, new BigDecimal("4.2"), new BigDecimal("60"),
                new BigDecimal("40"), new BigDecimal("35"), true));
        owner = customerAccount();
        as(owner, false);
        project = data(mvc.perform(post("/api/v1/design-projects").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Quán A\"}")).andExpect(status().isCreated())).get("id").asText();
        design = data(mvc.perform(post("/api/v1/designs/mine").contentType(MediaType.APPLICATION_JSON)
                .content("{\"productId\":\"" + productId + "\",\"sku\":\"" + sku
                        + "\",\"templateCode\":\"CUP12-BODY\",\"name\":\"Ly quán A\",\"projectId\":\"" + project
                        + "\"}"))
                .andExpect(status().isCreated())).get("id").asText();
        logo = data(mvc.perform(multipart("/api/v1/designs/" + design + "/assets")
                .file(new MockMultipartFile("file", "logo.png", "image/png", png(1200, 1200))))
                .andExpect(status().isCreated())).get("assetId").asText();
        double u = (surface.uFrom() + surface.uTo()) / 2;
        double v = (surface.vFrom() + surface.vTo()) / 2;
        String layout = "{\"schemaVersion\":2,\"templateCode\":\"CUP12-BODY\",\"sku\":\"" + sku + "\","
                + "\"print\":{\"methodCode\":\"SCREEN\",\"layout\":\"ONE_SIDE\",\"underbase\":false,\"inks\":[]},\"surfaces\":"
                + "{\"BODY\":{\"background\":{\"kind\":\"none\"},\"elements\":[{\"id\":\"logo\",\"type\":\"image\",\"inks\":[],\"tone\":\"flat\","
                + "\"assetId\":\"" + logo + "\",\"naturalWidthPx\":1200,\"naturalHeightPx\":1200,\"widthMm\":30,"
                + "\"heightMm\":30,\"placement\":{\"u\":" + u + ",\"v\":" + v + ",\"rotationDeg\":0,\"scale\":1}}]}}}";
        checksum = data(mvc.perform(put("/api/v1/designs/" + design + "/document")
                .contentType(MediaType.APPLICATION_JSON).content("{\"version\":0,\"document\":" + layout + "}"))
                .andExpect(status().isOk())).get("checksum").asText();
        artifact("CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8));
        artifact("PRINT_READY", "print.pdf", "application/pdf",
                PrintReadyPdf.paperCup(surface.flatWidth(), surface.flatHeight()));
        artifact("TECHNICAL_SPEC", "spec.pdf", "application/pdf", pdf(210, 297));
    }

    @Test
    void attachedToADraftListedDownloadedFrozenAtApprovalAndCarriedIntoARevision() throws Exception {
        byte[] ai = pdf(50, 50);
        // An Illustrator file declared as PostScript by the browser: stored as AI, under its own type.
        JsonNode original = data(upload("Logo quán A.ai", "application/postscript", ai, logo, "src-upload-0001")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.designId").value(design))
                .andExpect(jsonPath("$.data.assetId").value(logo))
                .andExpect(jsonPath("$.data.format").value("AI"))
                .andExpect(jsonPath("$.data.contentType").value("application/illustrator"))
                .andExpect(jsonPath("$.data.sizeBytes").value(ai.length))
                .andExpect(jsonPath("$.data.storedAt").exists()));
        String aiId = original.get("sourceFileId").asText();
        assertThat(jdbc.queryForObject("SELECT storage_key FROM design.design_source_file WHERE id = ?::uuid",
                String.class, aiId)).startsWith("design-sources/").endsWith(".ai");
        // A retry answers with the same file; the same key with other bytes is refused.
        upload("Logo quán A.ai", "application/postscript", ai, logo, "src-upload-0001")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.sourceFileId").value(aiId));
        upload("Logo quán A.ai", "application/postscript", pdf(60, 60), logo, "src-upload-0001")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("IDEMPOTENCY_KEY_REUSED"));
        // CorelDRAW arrives with no useful type; SVG is kept as the original, never shown.
        upload("logo.cdr", "application/octet-stream", CDR, null, null)
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.format").value("CDR"))
                .andExpect(jsonPath("$.data.contentType").value("application/vnd.corel-draw"));
        upload("logo.svg", "image/svg+xml", SVG, null, null)
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.format").value("SVG"));
        // Refused: bytes of another kind, an extension that is not a source file's, an image of no design of theirs.
        upload("fake.cdr", "application/vnd.corel-draw", ai, null, null)
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.errorCode").value("UNSUPPORTED_MEDIA_TYPE"));
        upload("brief.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", ai, null,
                null).andExpect(status().isUnsupportedMediaType());
        upload("logo.eps", "application/postscript", "%!PS-Adobe-3.0 EPSF-3.0\n".getBytes(StandardCharsets.US_ASCII),
                UUID.randomUUID().toString(), null).andExpect(status().isNotFound());
        assertThat(count(design)).isEqualTo(3);

        mvc.perform(get("/api/v1/designs/" + design + "/source-files")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].originalName").value("logo.svg"))
                .andExpect(jsonPath("$.data[2].sourceFileId").value(aiId));
        doReturn(new DownloadLink("https://storage.example/signed", Instant.now().plusSeconds(300)))
                .when(files).downloadLink(anyString(), anyString());
        mvc.perform(get("/api/v1/designs/" + design + "/source-files/" + aiId + "/download-url"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value("https://storage.example/signed"))
                .andExpect(jsonPath("$.data.expiresAt").exists());
        verify(files).downloadLink(anyString(), eq("Logo quán A.ai"));
        mvc.perform(get("/api/v1/designs/" + design + "/source-files/" + UUID.randomUUID() + "/download-url"))
                .andExpect(status().isNotFound());

        // Nobody else sees them, nor adds one.
        as(customerAccount(), false);
        mvc.perform(get("/api/v1/designs/" + design + "/source-files")).andExpect(status().isNotFound());
        upload("logo.svg", "image/svg+xml", SVG, null, null).andExpect(status().isNotFound());
        as(staff, false);
        mvc.perform(get("/api/v1/designs/" + design + "/source-files/" + aiId + "/download-url"))
                .andExpect(status().isNotFound());

        // Submitted, the design takes no more; the coordinator reads and downloads them.
        as(owner, false);
        mvc.perform(post("/api/v1/design-projects/" + project + "/review-rounds")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"imageRightsConfirmed\":true,\"designs\":[{\"id\":\"" + design + "\",\"version\":" + version() + "}]}"))
                .andExpect(status().isCreated());
        upload("logo-2.svg", "image/svg+xml", SVG, null, null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_DRAFT"));
        SalesForwarding.forwardRoundOf(salesReviews, jdbc, design);
        as(coordinator, true);
        mvc.perform(get("/api/v1/designs/" + design + "/source-files")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3));
        mvc.perform(get("/api/v1/designs/" + design + "/source-files/" + aiId + "/download-url"))
                .andExpect(status().isOk());

        // The approval freezes every source file in the snapshot.
        mvc.perform(post("/api/v1/designs/" + design + "/reviews").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"approved\":true,\"customerSku\":\""
                                + customerSku() + "\"" + com.stockflow.support.PlateChoices.member(jdbc, design) + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("APPROVED"));
        as(owner, false);
        JsonNode snapshot = data(mvc.perform(get("/api/v1/designs/" + design + "/snapshot"))
                .andExpect(status().isOk()));
        assertThat(snapshot.get("sourceFiles").findValuesAsText("format")).containsExactlyInAnyOrder("AI", "CDR", "SVG");
        UUID snapshotId = UUID.fromString(snapshot.get("id").asText());
        assertThat(designs.confirmedSourceFiles(snapshotId)).hasSize(3)
                .anySatisfy(file -> {
                    assertThat(file.sourceFileId()).hasToString(aiId);
                    assertThat(file.assetId()).hasToString(logo);
                    assertThat(file.originalName()).isEqualTo("Logo quán A.ai");
                    assertThat(file.contentType()).isEqualTo("application/illustrator");
                })
                .extracting(ConfirmedSourceFile::checksum).allSatisfy(sum -> assertThat(sum).hasSize(64));
        assertThat(jdbc.queryForObject("SELECT jsonb_array_length(source_files) FROM design.design_snapshot "
                + "WHERE id = ?", Integer.class, snapshotId)).isEqualTo(3);
        // The bundle's checksum is the one it always was: source files are not part of what the press prints.
        assertThat(designs.verifyForPrinting(snapshotId, snapshot.get("checksum").asText()).matching()).isTrue();

        // A revision gets the source files as it gets the images: same ids, same stored files.
        String revision = data(mvc.perform(post("/api/v1/designs/" + design + "/revisions"))
                .andExpect(status().isOk())).get("id").asText();
        assertThat(count(revision)).isEqualTo(3);
        mvc.perform(get("/api/v1/designs/" + revision + "/source-files")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.sourceFileId == '" + aiId + "')].assetId").value(logo));
    }

    @Test
    void aDesignHoldsAtMostTwentySourceFiles() throws Exception {
        tx.executeWithoutResult(s -> {
            for (int i = 0; i < 20; i++) {
                UUID id = UUID.randomUUID();
                jdbc.update("INSERT INTO design.design_source_file (draft_id, id, format, storage_key, original_name, "
                        + "content_type, size_bytes, checksum, created_at) VALUES (?::uuid, ?, 'SVG', "
                        + "'design-sources/2027/04/' || ? || '.svg', 'a.svg', 'image/svg+xml', 1, ?, NOW())",
                        design, id, id.toString(), "a".repeat(64));
            }
        });
        upload("logo.svg", "image/svg+xml", SVG, null, null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_SOURCE_FILE_LIMIT_REACHED"));
        assertThat(count(design)).isEqualTo(20);
    }

    private ResultActions upload(String name, String type, byte[] bytes, String assetId, String key) throws Exception {
        MockMultipartHttpServletRequestBuilder request = multipart("/api/v1/designs/" + design + "/source-files")
                .file(new MockMultipartFile("file", name, type, bytes));
        if (assetId != null) {
            request.param("assetId", assetId);
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return mvc.perform(request);
    }

    private long count(String designId) {
        return jdbc.queryForObject("SELECT count(*) FROM design.design_source_file WHERE draft_id = ?::uuid",
                Long.class, designId);
    }

    private void as(UUID user, boolean reviewer) {
        Set<PermissionCode> permissions = reviewer ? Set.of(PermissionCode.of("design-designs", Action.APPROVE),
                PermissionCode.of("design-designs", Action.READ)) : Set.of();
        when(users.current()).thenReturn(Optional.of(new CurrentUser(user, "test-" + user, Set.of(), permissions,
                DataScope.ALL, Set.of())));
    }

    private UUID customerAccount() {
        return tx.execute(s -> {
            UUID user = ReferenceRows.user(entityManager);
            UUID customer = ReferenceRows.customer(entityManager);
            jdbc.update("UPDATE customer.customer SET user_id = ?, tax_code = ? WHERE id = ?", user,
                    Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000_000L,
                            9_999_999_999L)), customer);
            return user;
        });
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM design.design_draft WHERE id = ?::uuid", Long.class, design);
    }

    private String customerSku() {
        return jdbc.queryForObject("SELECT sku FROM design.design_draft WHERE id = ?::uuid", String.class, design) + "-"
                + design.substring(design.length() - 12).toUpperCase(java.util.Locale.ROOT);
    }

    private void artifact(String role, String name, String type, byte[] bytes) throws Exception {
        mvc.perform(multipart("/api/v1/designs/" + design + "/artifacts")
                        .file(new MockMultipartFile("file", name, type, bytes))
                        .param("role", role).param("documentChecksum", checksum))
                .andExpect(status().isCreated());
    }

    private static byte[] png(int width, int height) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    private static byte[] pdf(double widthMm, double heightMm) throws Exception {
        try (var document = new PDDocument()) {
            document.addPage(new PDPage(new PDRectangle((float) (widthMm * 72 / 25.4), (float) (heightMm * 72 / 25.4))));
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        }
    }
}
