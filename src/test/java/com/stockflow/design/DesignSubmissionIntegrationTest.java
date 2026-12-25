package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.storage.UploadInspection;
import com.stockflow.contracts.DesignBatchSubmittedForReview;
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
import com.stockflow.support.RecordedEvents;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TemplateModelFiles;
import jakarta.persistence.EntityManager;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A customer submits their design (kltn-docs 12 §4.3), over HTTP - through its project, the only way a design is
 * submitted, here one design alone (BR-19, owner decision 2026-12-01): the server's preflight refuses with each finding
 * located and records the failure without moving the version; the three files must be rendered from the layout as it
 * is; passing, the design is locked, waits in the coordinator's queue, and the reviewers are told.
 */
@IntegrationTest
@Import({PostgresContainer.class, RecordedEvents.class})
@AutoConfigureMockMvc
class DesignSubmissionIntegrationTest {

    @Autowired MockMvc mvc;

    @Autowired com.stockflow.design.internal.service.DesignSalesReviewService salesReviews;
    @Autowired ProductService products;
    @Autowired ProductVariantService variants;
    @Autowired PrintConfigs printConfigs;
    @Autowired UomConversionService units;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @Autowired RecordedEvents.Recorder recorded;
    @MockitoBean UploadInspection inspection;
    @MockitoBean CurrentUserProvider users;

    private UUID staff;
    private UUID owner;
    private String sku;
    private String design;
    private String project;
    private String templateId;
    private PrintSurface surface;

    @BeforeEach
    void aDraftOnACupTemplateWithACartonSpec() throws Exception {
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        as(staff);
        String code = "SUB-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        UUID productId = products.create(new CreateProductCommand(code, "Ly giấy 12oz", null,
                "Ly", null, TaxClass.STANDARD, List.of())).productId();
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE product.products SET status = 'PUBLISHED', published_at = NOW() WHERE id = ?", productId);
            // Marked for the storefront: a design starts only on such a variant (kltn-docs 12 BR-02, 13 BR-19).
            jdbc.update("UPDATE product.variants SET status = 'PUBLISHED', published_at = NOW(), published_by = 'qa' "
                    + "WHERE product_id = ?", productId);
        });
        var variant = variants.list(productId, 0, 1).items().getFirst();
        sku = variant.sku();
        // Screen printing takes no bleed in the starting matrix (V20270421000200); this variant keeps the 3 mm it had, so
        // the print file's bleed is still checked (task 4.6, N2).
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO product.print_variant_rules (id, variant_id, "
                + "print_method_id, print_layout, allowed, frame_width_mm, safe_top_mm, safe_bottom_mm, safe_side_mm, "
                + "bleed_mm, reason, created_by) SELECT ?, ?, id, 'ONE_SIDE', TRUE, 60, 3, 3, 3, 3, 'test', 'test' "
                + "FROM product.print_methods WHERE code = 'SCREEN'", UUID.randomUUID(), variant.id()));
        String base = "/api/v1/products/" + productId + "/variants/" + variant.id() + "/customization-templates";
        JsonNode template = data(mvc.perform(TemplateModelFiles.create(base,
                "{\"code\":\"CUP12-BODY\",\"name\":\"Ly 12oz\",\"allowedFileFormats\":[\"image/png\"],"
                        + "\"maxFileSizeMb\":20,\"model\":{\"kind\":\"parametric-cup\",\"topDiameterMm\":90,"
                        + "\"bottomDiameterMm\":60,\"heightMm\":110,\"rimMm\":3,\"bandTopOffsetMm\":6,"
                        + "\"bandBottomOffsetMm\":8,\"material\":\"paper-white\"},\"printAreas\":[{\"code\":\"BODY\","
                        + "\"name\":\"Thân ly\"}]}")).andExpect(status().isCreated()));
        templateId = template.get("templateId").asText();
        mvc.perform(post(base + "/" + templateId + "/activation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + template.get("version") + "}")).andExpect(status().isOk());
        var config = printConfigs.byId(UUID.fromString(templateId)).orElseThrow();
        surface = PrintSurface.of(config.model(), config.printAreas().get(0),
                // The cup is printed by screen, whose tapered-cup artwork is a rectangle (V20270421000200).
                PrintArtwork.RECT_MEDIAN);
        // The carton a customer orders in (B25): without it the design cannot be submitted.
        units.add(new Sku(sku), new UomConversionDraft("CARTON", 50, new BigDecimal("4.2"), new BigDecimal("60"),
                new BigDecimal("40"), new BigDecimal("35"), true));
        owner = tx.execute(s -> {
            UUID user = ReferenceRows.user(entityManager);
            UUID customer = ReferenceRows.customer(entityManager);
            jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", user, customer);
            return user;
        });
        as(owner);
        // Every design is started in one of its customer's projects (BR-23.2).
        project = data(mvc.perform(post("/api/v1/design-projects").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Quán A\"}")).andExpect(status().isCreated())).get("id").asText();
        design = data(mvc.perform(post("/api/v1/designs/mine").contentType(MediaType.APPLICATION_JSON)
                .content("{\"productId\":\"" + productId + "\",\"sku\":\"" + sku
                        + "\",\"templateCode\":\"CUP12-BODY\",\"name\":\"Ly quán A\",\"projectId\":\"" + project
                        + "\"}"))
                .andExpect(status().isCreated())).get("id").asText();
    }

    private void as(UUID user) {
        when(users.current()).thenReturn(Optional.of(new CurrentUser(user, "test-" + user, Set.of(), Set.of(),
                DataScope.ALL, Set.of())));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    /** The black every image of these tests is painted in, unless it says otherwise: the server reads it as an ink. */
    private static final int BLACK = 0x1A1A1A;

    private static byte[] png(int width, int height) throws Exception {
        return bars(width, height, BLACK);
    }

    /** An image of equal upright bars, one for each of {@code colours}. */
    private static byte[] bars(int width, int height, int... colours) throws Exception {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < width; x++) {
            for (int y = 0; y < height; y++) {
                image.setRGB(x, y, colours[x * colours.length / width]);
            }
        }
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private long version() throws Exception {
        return data(mvc.perform(get("/api/v1/designs/" + design))).get("version").asLong();
    }

    private String uploadLogo(int px) throws Exception {
        return uploadLogo(png(px, px));
    }

    private String uploadLogo(byte[] image) throws Exception {
        return data(mvc.perform(multipart("/api/v1/designs/" + design + "/assets")
                .file(new MockMultipartFile("file", "logo.png", "image/png", image)))
                .andExpect(status().isCreated())).get("assetId").asText();
    }

    /** Saves a layout with one 30 mm logo at the front of the cup; returns the layout's checksum. */
    private String saveLogoLayout(String assetId) throws Exception {
        return saveLogoLayout(assetId, "");
    }

    /**
     * Saves a layout of screen printing on one side with one 30 mm black logo at the front of the cup, and
     * {@code inks} (JSON objects, comma-separated) as the print block's ink list; returns the layout's checksum.
     */
    private String saveLogoLayout(String assetId, String inks) throws Exception {
        double u = (surface.uFrom() + surface.uTo()) / 2;
        double v = (surface.vFrom() + surface.vTo()) / 2;
        String layout = "{\"schemaVersion\":2,\"templateCode\":\"CUP12-BODY\",\"sku\":\"" + sku + "\","
                + "\"print\":{\"methodCode\":\"SCREEN\",\"layout\":\"ONE_SIDE\",\"underbase\":false,\"inks\":["
                + inks + "]},\"surfaces\":{\"BODY\":{\"background\":{\"kind\":\"none\"},\"elements\":[{\"id\":\"logo\","
                + "\"type\":\"image\",\"inks\":[],\"tone\":\"flat\","
                + "\"assetId\":\"" + assetId + "\",\"naturalWidthPx\":1,\"naturalHeightPx\":1,\"widthMm\":30,"
                + "\"heightMm\":30,\"placement\":{\"u\":" + u + ",\"v\":" + v + ",\"rotationDeg\":0,\"scale\":1}}]}}}";
        return data(mvc.perform(put("/api/v1/designs/" + design + "/document").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version() + ",\"document\":" + layout + "}"))
                .andExpect(status().isOk())).get("checksum").asText();
    }

    /** A PDF of one page {@code widthMm} x {@code heightMm}, as the studio renders a print area or a spec sheet. */
    private static byte[] pdf(double widthMm, double heightMm) throws Exception {
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage(new org.apache.pdfbox.pdmodel.common.PDRectangle(
                    (float) (widthMm * 72 / 25.4), (float) (heightMm * 72 / 25.4))));
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        }
    }

    private void uploadFile(String role, String name, String type, byte[] bytes, String checksum) throws Exception {
        mvc.perform(multipart("/api/v1/designs/" + design + "/artifacts")
                        .file(new MockMultipartFile("file", name, type, bytes))
                        .param("role", role).param("documentChecksum", checksum))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.documentChecksum").value(checksum));
    }

    /** The three files the studio renders on submit, each naming {@code checksum}: the print file one page per area. */
    private void uploadFiles(String checksum) throws Exception {
        uploadFile("CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8), checksum);
        uploadFile("PRINT_READY", "print.pdf", "application/pdf",
                PrintReadyPdf.paperCup(surface.flatWidth(), surface.flatHeight()),
                checksum);
        uploadFile("TECHNICAL_SPEC", "spec.pdf", "application/pdf", pdf(210, 297), checksum);
    }

    /** The design alone, through its project: a review round of one design (BR-19). */
    private ResultActions submit(long version) throws Exception {
        return mvc.perform(post("/api/v1/design-projects/" + project + "/review-rounds")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"imageRightsConfirmed\":true,\"designs\":[{\"id\":\"" + design + "\",\"version\":" + version + "}]}"));
    }

    private List<String> decisions() {
        return jdbc.queryForList("SELECT decision FROM design.design_decision WHERE draft_id = ?::uuid "
                + "ORDER BY created_at, id", String.class, design);
    }

    @Test
    void aDesignThatFailsPreflightStaysADraftWithTheFindingsLocatedAndRecorded() throws Exception {
        // Started with no print method: a layout of version 1, refused until the customer chooses one.
        long before = version();
        submit(before)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_BATCH_PREFLIGHT_FAILED"))
                .andExpect(jsonPath("$.details.designs[0].designId").value(design))
                .andExpect(jsonPath("$.details.designs[0].issues[0].rule").value("PRINT_METHOD_REQUIRED"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].level").value("BLOCK"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].message")
                        .value(org.hamcrest.Matchers.containsString("pick a print method")))
                .andExpect(jsonPath("$.details.designs[0].issues[1].rule").value("EMPTY_DESIGN"));

        // 100 px over 30 mm is 85 DPI: under the template's 300.
        saveLogoLayout(uploadLogo(100));
        submit(version())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.details.designs[0].issues[0].rule").value("DPI_BELOW_MIN"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].surfaceCode").value("BODY"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].elementId").value("logo"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].values.dpi").value(85))
                .andExpect(jsonPath("$.details.designs[0].issues[0].values.minDpi").value(300));

        assertThat(decisions()).containsSubsequence("CREATED", "PREFLIGHT_FAILED", "PREFLIGHT_FAILED");
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.status").value("DRAFT"));
        assertThat(jdbc.queryForObject("SELECT notes FROM design.design_decision WHERE draft_id = ?::uuid AND "
                + "decision = 'PREFLIGHT_FAILED' ORDER BY created_at DESC, id DESC LIMIT 1", String.class, design))
                .isEqualTo("DPI_BELOW_MIN BODY/logo");
    }

    @Test
    void theFilesMustBeRenderedFromTheLayoutAsItIs() throws Exception {
        String checksum = saveLogoLayout(uploadLogo(1200));
        submit(version())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_BATCH_PREFLIGHT_FAILED"))
                .andExpect(jsonPath("$.details.designs[0].roles.length()").value(3));

        uploadFiles(checksum);
        // The customer moves something after rendering: the files no longer show the layout.
        String moved = saveLogoLayout(uploadLogo(1300));
        assertThat(moved).isNotEqualTo(checksum);
        submit(version())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.details.designs[0].roles[0]").value("CUSTOMER_PREVIEW"));
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.status").value("DRAFT"));
    }

    @Test
    void aDesignThatPassesIsLockedQueuedAndAnnounced() throws Exception {
        uploadFiles(saveLogoLayout(uploadLogo(1200)));
        long version = version();
        submit(version - 1).andExpect(status().isConflict());

        String round = data(submit(version).andExpect(status().isCreated())).get("roundId").asText();
        JsonNode submitted = data(mvc.perform(get("/api/v1/designs/" + design))
                .andExpect(jsonPath("$.data.status").value("SALES_REVIEW"))
                .andExpect(jsonPath("$.data.reviewRequestedAt").exists()));
        assertThat(submitted.get("version").asLong()).isGreaterThan(version);
        assertThat(decisions()).last().isEqualTo("SUBMITTED_FOR_REVIEW");
        assertThat(recorded.matching(DesignBatchSubmittedForReview.class,
                e -> e.roundId().toString().equals(round)))
                .singleElement().satisfies(event -> assertThat(event.designIds()).extracting(UUID::toString)
                        .containsExactly(design));

        // Locked while it waits (BR-07).
        mvc.perform(put("/api/v1/designs/" + design + "/name").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + submitted.get("version") + ",\"name\":\"x\"}"))
                .andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_DRAFT"));
        mvc.perform(multipart("/api/v1/designs/" + design + "/assets")
                        .file(new MockMultipartFile("file", "late.png", "image/png", png(10, 10))))
                .andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_DRAFT"));
        submit(submitted.get("version").asLong()).andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_DRAFT"));

        // The coordinator's queue holds it once Sales forwarded it (design-3d-print plan §11.1).
        as(staff);
        JsonNode rounds = data(mvc.perform(get("/api/v1/design-review-rounds")).andExpect(status().isOk()));
        assertThat(rounds.get("items").findValuesAsText("id")).doesNotContain(round);
        SalesForwarding.forwardAll(salesReviews, jdbc, round);
        rounds = data(mvc.perform(get("/api/v1/design-review-rounds")).andExpect(status().isOk()));
        assertThat(rounds.get("items").findValuesAsText("id")).contains(round);
    }

    @Test
    void aVariantNoLongerOnSaleOrWithoutACartonCannotBeSubmitted() throws Exception {
        uploadFiles(saveLogoLayout(uploadLogo(1200)));
        // BE-11: the template endpoint answers the submission's own two questions, before and after they change.
        mvc.perform(get("/api/v1/designs/" + design + "/template")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.designable").value(true))
                .andExpect(jsonPath("$.data.hasCartonSpec").value(true));
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'OWN', published_at = NULL, published_by = NULL WHERE sku = ?", sku);
            // The variant has no inventory item (V20270105000100): its cartons are found by its own id.
            jdbc.update("UPDATE inventory.uom_conversions SET active = FALSE WHERE variant_id = "
                    + "(SELECT id FROM product.variants WHERE sku = ?)", sku);
        });

        JsonNode issues = json.readTree(submit(version())
                .andExpect(status().isUnprocessableEntity())
                .andReturn().getResponse().getContentAsString()).get("details").get("designs").get(0).get("issues");
        assertThat(issues.findValuesAsText("rule")).containsExactly("VARIANT_UNAVAILABLE", "CARTON_SPEC_MISSING");
        assertThat(issues.get(0).has("surfaceCode")).isFalse();
        mvc.perform(get("/api/v1/designs/" + design + "/template")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.designable").value(false))
                .andExpect(jsonPath("$.data.hasCartonSpec").value(false));
    }

    @Test
    void onlyItsOwnerSubmitsADesign() throws Exception {
        long version = version();
        UUID stranger = tx.execute(s -> ReferenceRows.user(entityManager));
        as(stranger);
        submit(version).andExpect(status().isNotFound());
        as(owner);
        // Nothing past what starting it in its project wrote (BR-23.2).
        assertThat(decisions()).containsExactly("ADDED_TO_PROJECT", "CREATED");
    }

    /** Review of 2F-5: a template edited in place after the files were drawn on it leaves them outdated. */
    @Test
    void filesDrawnOnATemplateSinceEditedAreOutdated() throws Exception {
        uploadFiles(saveLogoLayout(uploadLogo(1200)));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customization_templates SET print_version = "
                + "print_version + 1 WHERE id = ?::uuid", templateId));

        submit(version())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_BATCH_PREFLIGHT_FAILED"))
                .andExpect(jsonPath("$.details.designs[0].roles.length()").value(3));
    }

    /** Review of 2F-5: the print file is checked before the design reaches the coordinator. */
    @Test
    void aPrintFileThePressCannotUseIsRefused() throws Exception {
        String checksum = saveLogoLayout(uploadLogo(1200));
        uploadFile("CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8), checksum);
        uploadFile("TECHNICAL_SPEC", "spec.pdf", "application/pdf", pdf(210, 297), checksum);

        uploadFile("PRINT_READY", "print.png", "image/png", png(8, 8), checksum);
        submit(version())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.details.designs[0].issues[0].rule").value("PRINT_FILE_INVALID"));

        // A PDF, but of A4 pages rather than the cup's unrolled wall: what was expected and what came, in millimetres.
        uploadFile("PRINT_READY", "print.pdf", "application/pdf", pdf(210, 297), checksum);
        submit(version())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.details.designs[0].issues[0].rule").value("PRINT_FILE_PAGE_SIZE"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].level").value("BLOCK"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].surfaceCode").value("BODY"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].values.artwork").value("RECT_MEDIAN"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].values.actualWidthMm").value(210.0))
                .andExpect(jsonPath("$.details.designs[0].issues[0].values.expectedWidthMm")
                        .value(Math.round(surface.flatWidth() * 100) / 100.0))
                .andExpect(jsonPath("$.details.designs[0].issues[0].message").value(org.hamcrest.Matchers.containsString("size")));
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.status").value("DRAFT"));
        assertThat(decisions()).last().isEqualTo("PREFLIGHT_FAILED");
    }

    /**
     * Task 4.6, N2: screen printing on this paper cup bleeds 3 mm (the variant rule of the setup), so the studio's page of before - its
     * BleedBox the trim - is refused with the bleed asked and what the file has.
     */
    @Test
    void aPrintFileWithoutTheMethodsBleedIsRefused() throws Exception {
        String checksum = saveLogoLayout(uploadLogo(1200));
        uploadFile("CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8), checksum);
        uploadFile("TECHNICAL_SPEC", "spec.pdf", "application/pdf", pdf(210, 297), checksum);
        uploadFile("PRINT_READY", "print.pdf", "application/pdf", pdf(surface.flatWidth(), surface.flatHeight()),
                checksum);

        submit(version())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.details.designs[0].issues[0].rule").value("PRINT_FILE_BLEED"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].level").value("BLOCK"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].values.bleedMm").value(3.0))
                .andExpect(jsonPath("$.details.designs[0].issues[0].values.page").value(1));
        assertThat(decisions()).last().isEqualTo("PREFLIGHT_FAILED");
    }

    // ---- the preflight under the print method (design-3d-print plan §4.3) ----

    private Optional<String> column(String sql) {
        return Optional.ofNullable(jdbc.queryForObject("SELECT " + sql + " FROM design.design_draft WHERE id = ?::uuid",
                String.class, design));
    }

    @Test
    void aDesignOverItsMethodsColourLimitIsRefusedWithEveryFindingAndItsLevel() throws Exception {
        uploadFiles(saveLogoLayout(uploadLogo(1200), "{\"hex\":\"#1A1A1A\"},{\"hex\":\"#FF0000\"},"
                + "{\"hex\":\"#00FF00\"},{\"hex\":\"#0000FF\"},{\"hex\":\"#D4AF37\",\"special\":true}"));
        long version = version();

        JsonNode issues = json.readTree(submit(version)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_BATCH_PREFLIGHT_FAILED"))
                .andReturn().getResponse().getContentAsString()).get("details").get("designs").get(0).get("issues");

        // Screen printing takes three colours: five is refused; the special ink is listed too, for the coordinator.
        assertThat(issues.findValuesAsText("rule")).contains("COLOR_COUNT_EXCEEDED", "SPECIAL_INK");
        for (JsonNode issue : issues) {
            if (issue.get("rule").asText().equals("COLOR_COUNT_EXCEEDED")) {
                assertThat(issue.get("level").asText()).isEqualTo("BLOCK");
                assertThat(issue.get("values").get("counted").asInt()).isEqualTo(5);
                assertThat(issue.get("values").get("limit").asInt()).isEqualTo(3);
            }
            if (issue.get("rule").asText().equals("SPECIAL_INK")) {
                assertThat(issue.get("level").asText()).isEqualTo("REVIEW");
            }
        }
        assertThat(version()).isEqualTo(version);
        assertThat(column("status")).contains("DRAFT");
        assertThat(column("counted_colours::text")).isEmpty();
        assertThat(decisions()).last().isEqualTo("PREFLIGHT_FAILED");
        // Only what blocks goes into the history.
        assertThat(jdbc.queryForObject("SELECT notes FROM design.design_decision WHERE draft_id = ?::uuid AND "
                + "decision = 'PREFLIGHT_FAILED' ORDER BY created_at DESC, id DESC LIMIT 1", String.class, design))
                .isEqualTo("COLOR_COUNT_EXCEEDED");
    }

    /** kltn-docs 12 BR-05, settled 2026-12-24: nobody declares an image's colours, so what the server reads counts. */
    @Test
    void theColoursReadInAnImageCountThoughTheLayoutListsNone() throws Exception {
        uploadFiles(saveLogoLayout(uploadLogo(bars(1200, 1200, 0xD82C35, 0x1B2A6B, 0x1F8A4C, 0xF2B705))));

        submit(version())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.details.designs[0].issues[0].rule").value("COLOR_COUNT_EXCEEDED"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].level").value("BLOCK"))
                .andExpect(jsonPath("$.details.designs[0].issues[0].values.counted").value(4))
                .andExpect(jsonPath("$.details.designs[0].issues[0].values.limit").value(3));
        assertThat(column("status")).contains("DRAFT");

        // One colour fewer is what screen printing takes: the same design goes, counted.
        uploadFiles(saveLogoLayout(uploadLogo(bars(1200, 1200, 0xD82C35, 0x1B2A6B, 0x1F8A4C))));
        submit(version()).andExpect(status().isCreated());
        assertThat(column("counted_colours::text")).contains("3");
        assertThat(column("review_flags::text")).contains("[]");
    }

    @Test
    void aDesignWithAFindingToReviewGoesFlaggedAndOneWithNoneGoesCountedAndClean() throws Exception {
        uploadFiles(saveLogoLayout(uploadLogo(1200), "{\"hex\":\"#1A1A1A\"},{\"hex\":\"#D4AF37\",\"special\":true}"));

        submit(version()).andExpect(status().isCreated());

        assertThat(column("status")).contains("SALES_REVIEW");
        assertThat(column("counted_colours::text")).contains("2");
        JsonNode flags = json.readTree(column("review_flags::text").orElseThrow());
        assertThat(flags).singleElement().satisfies(flag -> {
            assertThat(flag.get("rule").asText()).isEqualTo("SPECIAL_INK");
            assertThat(flag.has("surfaceCode")).isTrue();
            assertThat(flag.get("surfaceCode").isNull()).isTrue();
            assertThat(flag.get("values").get("hex").asText()).isEqualTo("#D4AF37");
        });
    }

    @Test
    void aCleanDesignIsSubmittedWithNoFlags() throws Exception {
        uploadFiles(saveLogoLayout(uploadLogo(1200), "{\"hex\":\"#1A1A1A\"}"));

        submit(version()).andExpect(status().isCreated());

        assertThat(column("counted_colours::text")).contains("1");
        assertThat(column("review_flags::text")).contains("[]");
        assertThat(column("print_method_code")).contains("SCREEN");
        assertThat(column("print_layout")).contains("ONE_SIDE");
    }

    @Test
    void theDryRunAnswersTheSubmissionsPreflightAndChangesNothing() throws Exception {
        // Version 1, no print method: the dry run says what the submission would.
        mvc.perform(post("/api/v1/designs/" + design + "/preflight"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passed").value(false))
                .andExpect(jsonPath("$.data.countedColours").doesNotExist())
                .andExpect(jsonPath("$.data.issues[0].rule").value("PRINT_METHOD_REQUIRED"));

        saveLogoLayout(uploadLogo(1200), "{\"hex\":\"#1A1A1A\"},{\"hex\":\"#FF0000\"},{\"hex\":\"#00FF00\"},"
                + "{\"hex\":\"#0000FF\"}");
        long version = version();
        List<String> before = decisions();
        mvc.perform(post("/api/v1/designs/" + design + "/preflight"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passed").value(false))
                .andExpect(jsonPath("$.data.countedColours").value(4))
                .andExpect(jsonPath("$.data.colourLimit").value(3))
                .andExpect(jsonPath("$.data.plates").value(4))
                .andExpect(jsonPath("$.data.issues[0].rule").value("COLOR_COUNT_EXCEEDED"))
                .andExpect(jsonPath("$.data.issues[0].level").value("BLOCK"));
        assertThat(version()).isEqualTo(version);
        assertThat(decisions()).isEqualTo(before);

        saveLogoLayout(uploadLogo(1200), "{\"hex\":\"#1A1A1A\"},{\"hex\":\"#D4AF37\",\"special\":true}");
        mvc.perform(post("/api/v1/designs/" + design + "/preflight"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.passed").value(true))
                .andExpect(jsonPath("$.data.reviewFlags").value(1))
                .andExpect(jsonPath("$.data.countedColours").value(2));

        // Its owner's draft only.
        as(tx.execute(s -> ReferenceRows.user(entityManager)));
        mvc.perform(post("/api/v1/designs/" + design + "/preflight")).andExpect(status().isNotFound());
    }

    @Test
    void thePrintColumnsFollowTheLayoutOnEverySave() throws Exception {
        assertThat(column("print_method_code")).isEmpty();
        String logo = uploadLogo(1200);
        saveLogoLayout(logo);
        assertThat(column("print_method_code")).contains("SCREEN");
        assertThat(column("print_layout")).contains("ONE_SIDE");

        // Saved back as version 1: the choice is gone from the layout and from the draft.
        String v1 = "{\"schemaVersion\":1,\"templateCode\":\"CUP12-BODY\",\"sku\":\"" + sku + "\",\"surfaces\":"
                + "{\"BODY\":{\"background\":{\"kind\":\"none\"},\"elements\":[]}}}";
        mvc.perform(put("/api/v1/designs/" + design + "/document").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version() + ",\"document\":" + v1 + "}")).andExpect(status().isOk());
        assertThat(column("print_method_code")).isEmpty();
        assertThat(column("print_layout")).isEmpty();
    }
}
