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
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.UploadInspection;
import com.stockflow.contracts.DesignReviewed;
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
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RecordedEvents;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesForwarding;
import com.stockflow.support.TemplateModelFiles;
import jakarta.persistence.EntityManager;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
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
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The coordinator decides a customer's design, over HTTP (kltn-docs 12 §4.4, §4.5): they read it while it waits;
 * returning needs a reason and gives the customer a draft again; approving stamps the print file, draws the production
 * instruction, freezes layout, images and template in a snapshot that verifies, and issues the customer's own SKU - in
 * one step, so a SKU that cannot be issued leaves the design pending (BR-09).
 *
 * <p>Before the coordinator, Sales (design-3d-print plan §11): a submitted design waits for its customer's salesperson,
 * who forwards it or returns it; the coordinator sees only what was forwarded. A return - at either step - names the
 * issues and may suggest another print method the customer takes with one click; approval confirms the colours and
 * plates. The setup forwards the first submission; the Sales tests return it and resubmit to get one waiting for Sales.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RecordedEvents.class})
@AutoConfigureMockMvc
class DesignReviewIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ProductService products;
    @Autowired ProductVariantService variants;
    @Autowired PrintConfigs printConfigs;
    @Autowired UomConversionService units;
    @Autowired DesignService designs;
    @Autowired FileStorage storage;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @Autowired RecordedEvents.Recorder recorded;
    @Autowired com.stockflow.design.internal.service.DesignSalesReviewService salesReviews;
    @Autowired com.stockflow.design.internal.service.DesignWithdrawalService withdrawals;
    @Autowired com.stockflow.product.api.PrintMethods printMethods;
    @Autowired org.springframework.context.ApplicationContext context;
    @MockitoBean UploadInspection inspection;
    @MockitoBean CurrentUserProvider users;
    /** The test store is local and signs no browser link; the view link is stubbed where it is asked for. */
    @MockitoSpyBean FileTransfers files;

    /** The cup template the design is drawn on; {@code CUP12-OTHER} names a second one on the same variant. */
    private static final String TEMPLATE = "{\"code\":\"CUP12-BODY\",\"name\":\"Ly 12oz\","
            + "\"allowedFileFormats\":[\"image/png\"],\"maxFileSizeMb\":20,\"model\":{\"kind\":\"parametric-cup\","
            + "\"topDiameterMm\":90,\"bottomDiameterMm\":60,\"heightMm\":110,\"rimMm\":3,"
            + "\"bandTopOffsetMm\":6,\"bandBottomOffsetMm\":8,\"material\":\"paper-white\"},\"printAreas\":[{"
            + "\"code\":\"BODY\",\"name\":\"Thân ly\"}]}";

    private UUID staff;
    private UUID coordinator;
    private UUID owner;
    private UUID customerId;
    private String sku;
    private String design;
    /** The review round the design waits in: a design is submitted only through its project (BR-19, 2026-12-01). */
    private String round;
    private String templateId;
    private String templatesBase;
    private String projectId;
    private UUID variantId;
    private String logo;
    private String taxCode;
    private PrintSurface surface;
    /** The same wall as flexo lays it out: the unrolled sector (FLAT_DEVELOPED), printed on a flat sheet. */
    private PrintSurface fan;

    @BeforeEach
    void aSubmittedDesign() throws Exception {
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        coordinator = tx.execute(s -> ReferenceRows.user(entityManager));
        as(staff, false);
        String code = "REV-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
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
        variantId = variant.id();
        // Screen printing takes no bleed in the starting matrix (V20270421000200); this variant keeps the 3 mm it had, so
        // the print file's bleed is still checked (task 4.6, N2).
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO product.print_variant_rules (id, variant_id, "
                + "print_method_id, print_layout, allowed, frame_width_mm, safe_top_mm, safe_bottom_mm, safe_side_mm, "
                + "bleed_mm, reason, created_by) SELECT ?, ?, id, 'ONE_SIDE', TRUE, 60, 3, 3, 3, 3, 'test', 'test' "
                + "FROM product.print_methods WHERE code = 'SCREEN'", UUID.randomUUID(), variantId));
        String base = "/api/v1/products/" + productId + "/variants/" + variant.id() + "/customization-templates";
        templatesBase = base;
        JsonNode template = data(mvc.perform(TemplateModelFiles.create(base, TEMPLATE)).andExpect(status().isCreated()));
        templateId = template.get("templateId").asText();
        mvc.perform(post(base + "/" + templateId + "/activation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + template.get("version") + "}")).andExpect(status().isOk());
        var config = printConfigs.byId(UUID.fromString(templateId)).orElseThrow();
        surface = PrintSurface.of(config.model(), config.printAreas().get(0),
                // The cup is printed by screen, whose tapered-cup artwork is a rectangle (V20270421000200).
                PrintArtwork.RECT_MEDIAN);
        fan = PrintSurface.of(config.model(), config.printAreas().get(0));
        units.add(new Sku(sku), new UomConversionDraft("CARTON", 50, new BigDecimal("4.2"), new BigDecimal("60"),
                new BigDecimal("40"), new BigDecimal("35"), true));
        taxCode = Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000_000L,
                9_999_999_999L));
        UUID[] account = tx.execute(s -> {
            UUID user = ReferenceRows.user(entityManager);
            UUID customer = ReferenceRows.customer(entityManager);
            jdbc.update("UPDATE customer.customer SET user_id = ?, tax_code = ? WHERE id = ?", user, taxCode,
                    customer);
            return new UUID[] {user, customer};
        });
        owner = account[0];
        customerId = account[1];
        as(owner, false);
        // Every design is started in one of its customer's projects (BR-23.2).
        String project = data(mvc.perform(post("/api/v1/design-projects").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Quán A\"}")).andExpect(status().isCreated())).get("id").asText();
        projectId = project;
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
        String checksum = data(mvc.perform(put("/api/v1/designs/" + design + "/document")
                .contentType(MediaType.APPLICATION_JSON).content("{\"version\":0,\"document\":" + layout + "}"))
                .andExpect(status().isOk())).get("checksum").asText();
        upload("CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8), checksum);
        upload("PRINT_READY", "print.pdf", "application/pdf",
                PrintReadyPdf.paperCup(surface.flatWidth(), surface.flatHeight()),
                checksum);
        upload("TECHNICAL_SPEC", "spec.pdf", "application/pdf", pdf(210, 297), checksum);
        round = data(mvc.perform(post("/api/v1/design-projects/" + project + "/review-rounds")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"imageRightsConfirmed\":true,\"designs\":[{\"id\":\"" + design + "\",\"version\":" + version() + "}]}"))
                .andExpect(status().isCreated())).get("roundId").asText();
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.status").value("SALES_REVIEW"));
        // Sales pass it on before the coordinator sees it (design-3d-print plan §11).
        SalesForwarding.forwardAll(salesReviews, jdbc, round);
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.status").value("PENDING_REVIEW"));
    }

    private void as(UUID user, boolean reviewer) {
        Set<PermissionCode> permissions = reviewer ? Set.of(PermissionCode.of("design-designs", Action.APPROVE),
                PermissionCode.of("design-designs", Action.READ)) : Set.of();
        when(users.current()).thenReturn(Optional.of(new CurrentUser(user, "test-" + user, Set.of(), permissions,
                DataScope.ALL, Set.of())));
    }

    /** A salesperson or Sales Manager: the Sales step's permissions, scoped by whom they act for in the database. */
    private void asSales(UUID user) {
        when(users.current()).thenReturn(Optional.of(new CurrentUser(user, "test-" + user, Set.of(),
                Set.of(PermissionCode.of("design-sales-reviews", Action.READ),
                        PermissionCode.of("design-sales-reviews", Action.APPROVE)), DataScope.ALL, Set.of())));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM design.design_draft WHERE id = ?::uuid", Long.class, design);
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

    private void upload(String role, String name, String type, byte[] bytes, String checksum) throws Exception {
        mvc.perform(multipart("/api/v1/designs/" + design + "/artifacts")
                        .file(new MockMultipartFile("file", name, type, bytes))
                        .param("role", role).param("documentChecksum", checksum))
                .andExpect(status().isCreated());
    }

    private ResultActions decide(long version, boolean approved, String notes) throws Exception {
        return mvc.perform(post("/api/v1/designs/" + design + "/reviews").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + ",\"approved\":" + approved
                        + (approved ? ",\"customerSku\":\"" + customerSku(design) + "\"" + com.stockflow.support.PlateChoices.member(jdbc, design) : "")
                        + (notes == null ? "" : ",\"notes\":\"" + notes + "\"") + "}"));
    }

    /** The customer SKU the Production Coordinator types for {@code design}: its variant's SKU and a hyphen (12 §4.5). */
    private String customerSku(String design) {
        return jdbc.queryForObject("SELECT sku FROM design.design_draft WHERE id = ?::uuid", String.class, design) + "-"
                + design.substring(design.length() - 12).toUpperCase(java.util.Locale.ROOT);
    }

    private List<String> decisions() {
        return jdbc.queryForList("SELECT decision FROM design.design_decision WHERE draft_id = ?::uuid "
                + "ORDER BY created_at, id", String.class, design);
    }

    @Test
    void aReviewerReadsTheDesignWhileItWaitsAndNobodyElseDoes() throws Exception {
        as(coordinator, true);
        String base = "/api/v1/designs/" + design;
        mvc.perform(get(base)).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PENDING_REVIEW"));
        mvc.perform(get(base + "/document")).andExpect(status().isOk());
        mvc.perform(get(base + "/template")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("CUP12-BODY"))
                .andExpect(jsonPath("$.data.frozen").value(false));
        // The layout places the logo; a second upload the customer never used says so (12 §3).
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO design.design_asset (id, draft_id, storage_key, "
                + "original_name, content_type, size_bytes, checksum, width_px, height_px, created_at, created_by) "
                + "SELECT gen_random_uuid(), draft_id, storage_key || '-unused', 'unused.png', "
                + "content_type, size_bytes, checksum, width_px, height_px, created_at - interval '1 minute', created_by "
                + "FROM design.design_asset WHERE draft_id = ?::uuid", design));
        mvc.perform(get(base + "/assets")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].assetId").value(logo))
                .andExpect(jsonPath("$.data[0].inLayout").value(true))
                .andExpect(jsonPath("$.data[1].originalName").value("unused.png"))
                .andExpect(jsonPath("$.data[1].inLayout").value(false));
        String artifact = data(mvc.perform(get(base + "/artifacts")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[*].outdated").value(org.hamcrest.Matchers.everyItem(
                        org.hamcrest.Matchers.is(false)))))
                .get(0).get("artifactId").asText();
        // "Xem" opens the file in a tab: a link of its own, given to whoever may read the design.
        doReturn(new DownloadLink("https://storage.example/inline", java.time.Instant.now().plusSeconds(300)))
                .when(files).viewLink(anyString());
        mvc.perform(get(base + "/artifacts/" + artifact + "/view-url")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.url").value("https://storage.example/inline"))
                .andExpect(jsonPath("$.data.expiresAt").exists());
        mvc.perform(get(base + "/artifacts/" + UUID.randomUUID() + "/view-url")).andExpect(status().isNotFound());
        mvc.perform(get(base + "/history")).andExpect(status().isOk());

        as(staff, false);
        mvc.perform(get(base)).andExpect(status().isNotFound());
        mvc.perform(get(base + "/document")).andExpect(status().isNotFound());
        mvc.perform(get(base + "/artifacts/" + artifact + "/view-url")).andExpect(status().isNotFound());
    }

    @Test
    void aReturnedDesignIsADraftAgainWithTheReason() throws Exception {
        as(coordinator, true);
        long version = version();
        decide(version, false, null).andExpect(status().isBadRequest());
        decide(version, false, "Logo quá sát mép, xin dời vào giữa")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.reviewNotes").value("Logo quá sát mép, xin dời vào giữa"))
                .andExpect(jsonPath("$.data.reviewedBy").value(coordinator.toString()))
                .andExpect(jsonPath("$.data.reviewedAt").exists());

        assertThat(decisions()).last().isEqualTo("RETURNED");
        assertThat(recorded.matching(DesignReviewed.class, e -> e.designId().toString().equals(design)))
                .singleElement().satisfies(event -> assertThat(event.outcome()).isEqualTo("RETURNED"));
        // No longer waiting in its round, and the customer may change it again.
        mvc.perform(get("/api/v1/design-review-rounds/" + round))
                .andExpect(jsonPath("$.data.designs[?(@.designId == '" + design + "')].outcome").value("RETURNED"))
                .andExpect(jsonPath("$.data.designs[?(@.designId == '" + design + "')].design").isEmpty());
        as(owner, false);
        // The customer learns who returned it, by name, on the design and on its history.
        String coordinatorName = jdbc.queryForObject(
                "SELECT COALESCE(NULLIF(full_name, ''), username) FROM identity.app_user WHERE id = ?", String.class,
                coordinator);
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewedByName").value(coordinatorName));
        mvc.perform(get("/api/v1/designs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.id == '" + design + "')].reviewedByName").value(coordinatorName));
        // The to-do list's "returned for changes": this draft, counted; a never-submitted draft is not.
        mvc.perform(post("/api/v1/designs/mine").contentType(MediaType.APPLICATION_JSON)
                .content("{\"productId\":\"" + jdbc.queryForObject("SELECT product_id FROM design.design_draft "
                        + "WHERE id = ?::uuid", String.class, design) + "\",\"sku\":\"" + sku
                        + "\",\"templateCode\":\"CUP12-BODY\",\"name\":\"Ly chưa gửi\",\"projectId\":\"" + projectId
                        + "\"}")).andExpect(status().isCreated());
        mvc.perform(get("/api/v1/designs").param("returned", "true")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(design))
                .andExpect(jsonPath("$.data.items[0].reviewedAt").exists());
        mvc.perform(get("/api/v1/designs").param("returned", "true").param("status", "APPROVED"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/designs/" + design + "/history")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].decision").value("RETURNED"))
                .andExpect(jsonPath("$.data.items[0].actorId").value(coordinator.toString()))
                .andExpect(jsonPath("$.data.items[0].actorName").value(coordinatorName));
        mvc.perform(put("/api/v1/designs/" + design + "/name").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version() + ",\"name\":\"Ly quán A - sửa\"}")).andExpect(status().isOk());
    }

    @Test
    void anApprovedDesignIsFrozenStampedAndGivenItsOwnSku() throws Exception {
        as(coordinator, true);
        decide(version() - 1, true, null).andExpect(status().isConflict());
        decide(version(), true, "In đúng màu Pantone 186C")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));

        // Decided: no review is about the files any more, and the layout still names the images it placed.
        mvc.perform(get("/api/v1/designs/" + design + "/artifacts")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].outdated").isEmpty());
        mvc.perform(get("/api/v1/designs/" + design + "/assets"))
                .andExpect(jsonPath("$.data[0].inLayout").value(true));

        as(owner, false);
        JsonNode snapshot = data(mvc.perform(get("/api/v1/designs/" + design + "/snapshot")).andExpect(status().isOk()));
        assertThat(snapshot.get("artifacts").findValuesAsText("role"))
                .containsExactlyInAnyOrder("CUSTOMER_PREVIEW", "PRINT_READY", "TECHNICAL_SPEC", "PRODUCTION_INSTRUCTION");
        assertThat(snapshot.get("documentChecksum").asText()).hasSize(64);
        assertThat(snapshot.get("document").get("surfaces").get("BODY").get("elements").get(0).get("assetId").asText())
                .isEqualTo(logo);
        assertThat(snapshot.get("assets").findValuesAsText("assetId")).containsExactly(logo);
        // Owner item 8: the print as approved, from the snapshot - on the snapshot and on the design, in a list too.
        var frozen = jdbc.queryForMap("SELECT s.colour_count, s.plate_count, a.print_rule_fingerprint "
                + "FROM design.design_snapshot s JOIN design.design_artifact a ON a.id = s.artifact_id "
                + "WHERE s.draft_id = ?::uuid", design);
        assertThat(frozen.get("print_rule_fingerprint")).asString().hasSize(64);
        for (JsonNode print : List.of(snapshot.get("print"),
                data(mvc.perform(get("/api/v1/designs/" + design))).get("print").get("confirmed"),
                data(mvc.perform(get("/api/v1/designs"))).get("items").findParents("id").stream()
                        .filter(d -> design.equals(d.get("id").asText())).findFirst().orElseThrow()
                        .get("print").get("confirmed"))) {
            assertThat(print.get("methodCode").asText()).isEqualTo("SCREEN");
            assertThat(print.get("methodName").asText()).isNotBlank().isNotEqualTo("SCREEN");
            assertThat(print.get("layout").asText()).isEqualTo("ONE_SIDE");
            assertThat(print.get("colourCount").asInt()).isEqualTo(((Number) frozen.get("colour_count")).intValue());
            assertThat(print.get("plateCount").asInt()).isEqualTo(((Number) frozen.get("plate_count")).intValue());
            assertThat(print.get("overLimitReason")).isNull();
            assertThat(print.get("ruleFingerprint").asText()).isEqualTo(frozen.get("print_rule_fingerprint"));
        }
        String customerSku = snapshot.get("customerSku").asText();
        // The code the coordinator typed (12 §4.5, chốt lại 2026-12-05).
        assertThat(customerSku).isEqualTo(customerSku(design)).startsWith(sku + "-");
        assertThat(jdbc.queryForObject("SELECT status FROM product.customer_skus WHERE sku = ?", String.class,
                customerSku)).isEqualTo("ACTIVE");
        // Q5: the approval issues the SKU and nothing in inventory; its item comes with the first order of it.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory.inventory_items WHERE sku = ?", Long.class,
                customerSku)).isZero();

        // The snapshot adds up, layout and images included, and the files are where it says.
        UUID snapshotId = UUID.fromString(snapshot.get("id").asText());
        assertThat(designs.verifySnapshot(snapshotId, customerId).checksum()).isEqualTo(snapshot.get("checksum").asText());
        assertThat(designs.verifyForPrinting(snapshotId, snapshot.get("checksum").asText()).matching()).isTrue();

        // The design file carries its boxes - the whole page, one print area - and the PDF/X-4 identification.
        String printKey = jdbc.queryForObject("SELECT storage_key FROM design.design_artifact WHERE id = ?::uuid",
                String.class, snapshot.get("artifacts").findParents("role").stream()
                        .filter(a -> a.get("role").asText().equals("PRINT_READY")).findFirst().orElseThrow()
                        .get("artifactId").asText());
        try (var in = storage.download(printKey); PDDocument stamped = Loader.loadPDF(in.readAllBytes())) {
            assertThat(stamped.getDocumentInformation().getCustomMetadataValue("GTS_PDFXVersion"))
                    .isEqualTo("PDF/X-4");
            assertThat(stamped.getDocumentInformation().getTrapped()).isEqualTo("False");
            PDRectangle trim = stamped.getPage(0).getTrimBox();
            assertThat((double) trim.getWidth()).isCloseTo(surface.flatWidth() * 72 / 25.4, within(0.01));
            // The method's 3 mm bleed round it, as the file had it (task 4.6, N2).
            assertThat((double) stamped.getPage(0).getBleedBox().getWidth())
                    .isCloseTo((surface.flatWidth() + 6) * 72 / 25.4, within(0.01));
            assertThat(stamped.getDocumentCatalog().getMetadata()).isNotNull();
            // Named by its template and design: the variant's SKU is not the customer's.
            assertThat(stamped.getDocumentInformation().getTitle()).isEqualTo("Print file CUP12-BODY, design " + design)
                    .doesNotContain(sku);
        }

        // The production instruction names the SKU the customer was issued, not the variant it was drawn on.
        String sheetKey = jdbc.queryForObject("SELECT storage_key FROM design.design_artifact WHERE id = ?::uuid",
                String.class, snapshot.get("artifacts").findParents("role").stream()
                        .filter(a -> a.get("role").asText().equals("PRODUCTION_INSTRUCTION")).findFirst().orElseThrow()
                        .get("artifactId").asText());
        try (var in = storage.download(sheetKey); PDDocument sheet = Loader.loadPDF(in.readAllBytes())) {
            String text = new org.apache.pdfbox.text.PDFTextStripper().getText(sheet);
            assertThat(text.lines().filter(line -> line.contains("Mã hàng của khách")))
                    .singleElement().asString().contains(customerSku);
            assertThat(text.lines().filter(line -> line.startsWith("Quy cách")))
                    .anySatisfy(line -> assertThat(line).contains(sku));
        }

        assertThat(decisions()).last().isEqualTo("APPROVED");
        // The coordinator's note stays in the history with the decision (BR-13).
        assertThat(jdbc.queryForObject("SELECT notes FROM design.design_decision WHERE draft_id = ?::uuid AND "
                + "decision = 'APPROVED'", String.class, design)).contains(customerSku, "In đúng màu Pantone 186C");
        assertThat(recorded.matching(DesignReviewed.class, e -> e.designId().toString().equals(design)))
                .singleElement().satisfies(event -> {
                    assertThat(event.outcome()).isEqualTo("APPROVED");
                    assertThat(event.sku()).isEqualTo(customerSku);
                });
        // The approved design reopens on the template as approved, whatever happens to the template since.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customization_templates SET name = 'Đổi tên' "
                + "WHERE id = ?::uuid", templateId));
        mvc.perform(get("/api/v1/designs/" + design + "/template")).andExpect(jsonPath("$.data.name").value("Ly 12oz"))
                .andExpect(jsonPath("$.data.frozen").value(true));

        // The snapshot's picture names the design it was approved from: the customer SKU page reads its 2D and 3D there.
        doReturn(new DownloadLink("https://storage.example/inline", java.time.Instant.now().plusSeconds(300)))
                .when(files).viewLink(anyString());
        mvc.perform(get("/api/v1/design-snapshots/" + snapshotId + "/preview").param("customerId", customerId.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.designId").value(design));

        // A design approved before snapshots kept their template is read on today's, and says so.
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");   // a snapshot never changes
            jdbc.update("UPDATE design.design_snapshot SET document = NULL, document_checksum = NULL, assets = NULL, "
                    + "template = NULL WHERE id = ?", snapshotId);
        });
        mvc.perform(get("/api/v1/designs/" + design + "/template")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("Đổi tên"))
                .andExpect(jsonPath("$.data.frozen").value(false));
    }

    @Test
    void aSkuThatCannotBeIssuedLeavesTheDesignPending() throws Exception {
        // The variant stopped being sold after the design was submitted (kltn-docs 12 edge cases): no SKU, no approval.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'OWN', published_at = NULL, published_by = NULL WHERE sku = ?", sku));
        as(coordinator, true);

        decide(version(), true, null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_SKU_SOURCE_UNAVAILABLE"));

        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.status").value("PENDING_REVIEW"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_snapshot WHERE draft_id = ?::uuid",
                Long.class, design)).isZero();
        assertThat(decisions()).doesNotContain("APPROVED");
        // Returned with a reason, the customer chooses another variant with a new design.
        decide(version(), false, "Quy cách đã ngừng bán").andExpect(status().isOk());
    }

    /**
     * FE request BE-2: the queue says whose each design is, the approval answers with the SKU it issued, and the
     * customer's list of approved designs carries it - the snapshot that also holds it is the owner's alone.
     */
    @Test
    void theQueueNamesTheCustomerAndTheApprovedDesignCarriesItsOwnSku() throws Exception {
        String customerName = jdbc.queryForObject("SELECT full_name FROM customer.customer WHERE id = ?",
                String.class, customerId);
        as(coordinator, true);
        JsonNode roundRead = data(mvc.perform(get("/api/v1/design-review-rounds/" + round)).andExpect(status().isOk()));
        assertThat(roundRead.get("customerName").asText()).isEqualTo(customerName);
        JsonNode queued = roundRead.get("designs").get(0).get("design");
        assertThat(queued.get("id").asText()).isEqualTo(design);
        assertThat(queued.get("customerSku")).as("no SKU before the approval").isNull();

        JsonNode approved = data(decide(version(), true, null).andExpect(status().isOk()));
        String issued = jdbc.queryForObject("SELECT c.sku FROM product.customer_skus c JOIN design.design_snapshot s "
                + "ON s.id = c.design_snapshot_id WHERE s.draft_id = ?::uuid", String.class, design);
        assertThat(approved.get("customerSku").asText()).isEqualTo(issued);
        assertThat(approved.get("customerName").asText()).isEqualTo(customerName);

        as(owner, false);
        mvc.perform(get("/api/v1/designs").param("status", "APPROVED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.id == '" + design + "')].customerSku").value(issued))
                .andExpect(jsonPath("$.data.items[?(@.id == '" + design + "')].customerName").value(customerName));
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.customerSku").value(issued));
    }

    /**
     * The list of rounds reads every round by default; {@code status} narrows it to the waiting or the decided ones. A
     * decision moves its round to the top by stamping it, so the one decided just now is first among all of them.
     */
    @Test
    void aDecidedRoundMovesFromWaitingToDecidedAndGoesToTheTopOfAll() throws Exception {
        // Our round last changed two days ago, so only the decision can bring it to the top.
        jdbc.update("UPDATE design.design_review_round SET last_modified_at = NOW() - INTERVAL '2 days' "
                + "WHERE id = ?::uuid", round);
        as(coordinator, true);
        String path = "/api/v1/design-review-rounds";
        assertThat(data(mvc.perform(get(path).param("status", "WAITING")).andExpect(status().isOk()))
                .get("items").findValuesAsText("id")).contains(round);
        assertThat(data(mvc.perform(get(path).param("status", "DECIDED")).andExpect(status().isOk()))
                .get("items").findValuesAsText("id")).doesNotContain(round);

        decide(version(), true, null).andExpect(status().isOk());

        assertThat(data(mvc.perform(get(path).param("status", "WAITING")).andExpect(status().isOk()))
                .get("items").findValuesAsText("id")).doesNotContain(round);
        assertThat(data(mvc.perform(get(path).param("status", "DECIDED")).andExpect(status().isOk()))
                .get("items").findValuesAsText("id")).contains(round);
        JsonNode all = data(mvc.perform(get(path)).andExpect(status().isOk())).get("items");
        assertThat(all.findValuesAsText("id")).as("no status reads waiting and decided alike").contains(round);
        assertThat(all.get(0).get("id").asText()).as("just decided, so changed last").isEqualTo(round);
        assertThat(all.get(0).get("closedAt").isNull()).isFalse();
        mvc.perform(get(path).param("status", "NOPE")).andExpect(status().isBadRequest());
    }

    /**
     * Decision 3: files drawn on a print configuration edited since are refused at review in the reviewer's words -
     * the customer renders them again - under the code the customer's own refusal carries.
     */
    @Test
    void filesOutdatedAtReviewAreToldToTheReviewer() throws Exception {
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.customization_templates SET print_version = "
                + "print_version + 1 WHERE id = ?::uuid", templateId));
        as(coordinator, true);
        filesSay(true);

        mvc.perform(post("/api/v1/designs/" + design + "/reviews").header("Accept-Language", "vi")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"approved\":true,\"customerSku\":\""
                                + customerSku(design) + "\"" + com.stockflow.support.PlateChoices.member(jdbc, design) + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_FILES_OUTDATED"))
                .andExpect(jsonPath("$.message").value("Bộ file in của thiết kế này được xuất theo cấu hình in cũ; "
                        + "khách cần xuất lại và gửi duyệt lại."));
        mvc.perform(post("/api/v1/designs/" + design + "/reviews").header("Accept-Language", "en")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"approved\":true,\"customerSku\":\""
                                + customerSku(design) + "\"" + com.stockflow.support.PlateChoices.member(jdbc, design) + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("the customer must")));
        assertThat(decisions()).doesNotContain("APPROVED");
    }

    /** FE request BE-18: the customer who designs and the Sales Manager read the same font list. */
    @Test
    void theStudiosFontsAreListedInOrder() throws Exception {
        for (boolean reviewer : new boolean[] {false, true}) {
            as(reviewer ? coordinator : owner, reviewer);
            mvc.perform(get("/api/v1/design-fonts"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(14))
                    .andExpect(jsonPath("$.data[0].code").value("be-vietnam-pro"))
                    .andExpect(jsonPath("$.data[0].label").value("Be Vietnam Pro"))
                    .andExpect(jsonPath("$.data[7].code").value("pacifico"))
                    .andExpect(jsonPath("$.data[7].label").value("Pacifico"))
                    .andExpect(jsonPath("$.data[13].code").value("bungee"));
        }
    }

    // ---- decision 1: the print version ----

    private JsonNode template(String id) throws Exception {
        return data(mvc.perform(get(templatesBase + "/" + id)).andExpect(status().isOk()));
    }

    private ResultActions activation(String id, String action) throws Exception {
        return mvc.perform(post(templatesBase + "/" + id + "/" + action).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + template(id).get("version") + "}"));
    }

    private ResultActions edit(String json) throws Exception {
        return mvc.perform(put(templatesBase + "/" + templateId).contentType(MediaType.APPLICATION_JSON)
                .content(json.substring(0, json.length() - 1) + ",\"version\":" + template(templateId).get("version")
                        + "}"));
    }

    /**
     * Decision 1: renaming the template, retiring it by activating another on the variant, deactivating and activating
     * it again, and attaching a reference die-line change nothing the files are drawn on - the design waiting for
     * review stays approvable, and the template says one design waits on it.
     */
    @Test
    void whatTheFilesAreNotDrawnOnLeavesAPendingDesignApprovable() throws Exception {
        long printVersion = template(templateId).get("printVersion").asLong();
        long lockVersion = template(templateId).get("version").asLong();
        assertThat(template(templateId).get("pendingReviewCount").asLong()).isEqualTo(1);

        String other = data(mvc.perform(TemplateModelFiles.create(templatesBase,
                TEMPLATE.replace("CUP12-BODY", "CUP12-OTHER"))).andExpect(status().isCreated())).get("templateId")
                .asText();
        activation(other, "activation").andExpect(status().isOk());
        assertThat(template(templateId).get("active").asBoolean()).as("retired by the other's activation").isFalse();
        activation(other, "deactivation").andExpect(status().isOk());
        activation(templateId, "activation").andExpect(status().isOk());
        edit(TEMPLATE.replace("\"name\":\"Ly 12oz\"", "\"name\":\"Ly 12oz - đổi tên\""))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.name").value("Ly 12oz - đổi tên"));
        mvc.perform(multipart(templatesBase + "/" + templateId + "/reference-file")
                        .file(new MockMultipartFile("file", "khuon-ly.png", "image/png", png(20, 10)))
                        .param("version", template(templateId).get("version").asText())
                        .with(request -> {
                            request.setMethod("PUT");
                            return request;
                        }))
                .andExpect(status().isOk());

        JsonNode now = template(templateId);
        assertThat(now.get("version").asLong()).as("every write moved the lock").isGreaterThan(lockVersion);
        assertThat(now.get("printVersion").asLong()).isEqualTo(printVersion);
        assertThat(now.get("pendingReviewCount").asLong()).isEqualTo(1);
        assertThat(template(other).get("pendingReviewCount").asLong()).as("only the designs on that template")
                .isZero();
        as(coordinator, true);
        decide(version(), true, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("APPROVED"));
        as(staff, false);
        assertThat(template(templateId).get("pendingReviewCount").asLong()).as("decided, it waits no more").isZero();
    }

    /** Decision 1: raising the minimum resolution changes what the files must meet - they are outdated. */
    @Test
    void aChangeOfWhatTheFilesAreDrawnOnOutdatesThem() throws Exception {
        long printVersion = template(templateId).get("printVersion").asLong();
        edit(TEMPLATE.replace("\"maxFileSizeMb\":20,", "\"maxFileSizeMb\":20,\"minDpi\":600,"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.printVersion").value(printVersion + 1));

        as(coordinator, true);
        decide(version(), true, null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_FILES_OUTDATED"));
        assertThat(decisions()).doesNotContain("APPROVED");
    }

    /** Decision 1: the band's offsets place the print area the design file is drawn on. */
    @Test
    void aChangeOfThePrintAreaOutdatesTheFiles() throws Exception {
        long printVersion = template(templateId).get("printVersion").asLong();
        // A measurement comes with the .glb it was taken from (ModelFileRules).
        String moved = TEMPLATE.replace("\"bandTopOffsetMm\":6", "\"bandTopOffsetMm\":7");
        mvc.perform(TemplateModelFiles.updateWithFile(templatesBase + "/" + templateId,
                        moved.substring(0, moved.length() - 1) + ",\"version\":" + template(templateId).get("version")
                                + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.printVersion").value(printVersion + 1));
        // Its name is a label: no file depends on it.
        edit(moved.replace("Thân ly", "Thân"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.printVersion").value(printVersion + 1));

        as(coordinator, true);
        decide(version(), true, null).andExpect(jsonPath("$.errorCode").value("DESIGN_FILES_OUTDATED"));
    }

    @Test
    void onlyAPendingDesignIsDecided() throws Exception {
        as(coordinator, true);
        decide(version(), false, "Chưa đạt").andExpect(status().isOk());
        decide(version(), true, null).andExpect(status().isConflict());
    }

    // ---- Sales before the coordinator, returns with issues and a suggestion, the confirmed count (task 2.14, 2.4) ----

    /** The coordinator returns the setup's design; the customer submits it again, so it waits for Sales. */
    private String returnAndResubmit() throws Exception {
        as(coordinator, true);
        decide(version(), false, "Gửi lại").andExpect(status().isOk());
        return resubmit();
    }

    private String resubmit() throws Exception {
        as(owner, false);
        String again = data(mvc.perform(post("/api/v1/design-projects/" + projectId + "/review-rounds")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"imageRightsConfirmed\":true,\"designs\":[{\"id\":\"" + design + "\",\"version\":"
                                + version() + "}]}"))
                .andExpect(status().isCreated())).get("roundId").asText();
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.status").value("SALES_REVIEW"));
        return again;
    }

    private ResultActions forward(String roundId, long version) throws Exception {
        return mvc.perform(post("/api/v1/design-sales-reviews/" + roundId + "/forwardings")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"designs\":[{\"id\":\"" + design + "\",\"version\":" + version + "}]}"));
    }

    private List<String> salesQueue() throws Exception {
        return data(mvc.perform(get("/api/v1/design-sales-reviews")).andExpect(status().isOk()))
                .get("items").findValuesAsText("id");
    }

    private List<String> coordinatorQueue() throws Exception {
        return data(mvc.perform(get("/api/v1/design-review-rounds")).andExpect(status().isOk()))
                .get("items").findValuesAsText("id");
    }

    /** Another print method or layout the template offers, one side first: what a return may suggest. */
    private com.stockflow.product.api.PrintOption anotherOption() {
        return printMethods.optionsOf(UUID.fromString(templateId)).stream()
                .filter(o -> !("SCREEN".equals(o.methodCode()) && "ONE_SIDE".equals(o.printLayout())))
                .min(java.util.Comparator.comparing(o -> "ONE_SIDE".equals(o.printLayout()) ? 0 : 1))
                .orElseThrow(() -> new AssertionError("the template offers only SCREEN on one side"));
    }

    @Test
    void salesSeeTheirCustomersRoundsAndTheCoordinatorOnlyWhatSalesForwarded() throws Exception {
        var owners = new com.stockflow.support.SalesOwners(context);
        UUID salesperson = owners.salesperson();
        UUID otherSalesperson = owners.salesperson();
        owners.own(customerId, salesperson);
        UUID manager = SalesForwarding.manager(jdbc);
        String again = returnAndResubmit();

        // Waiting for Sales: the coordinator neither lists nor opens it.
        as(coordinator, true);
        assertThat(coordinatorQueue()).doesNotContain(again);
        mvc.perform(get("/api/v1/design-review-rounds/" + again)).andExpect(status().isNotFound());
        decide(version(), true, null).andExpect(status().isConflict());

        // The customer's salesperson and a Sales Manager see it; another salesperson does not.
        asSales(otherSalesperson);
        assertThat(salesQueue()).doesNotContain(again);
        mvc.perform(get("/api/v1/design-sales-reviews/" + again)).andExpect(status().isNotFound());
        forward(again, version()).andExpect(status().isNotFound());
        asSales(manager);
        assertThat(salesQueue()).contains(again);
        asSales(salesperson);
        assertThat(salesQueue()).contains(again);
        mvc.perform(get("/api/v1/design-sales-reviews/" + again)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.imageRightsTerms").value("IMAGE-RIGHTS/1"))
                .andExpect(jsonPath("$.data.designs[0].designId").value(design))
                .andExpect(jsonPath("$.data.designs[0].salesOutcome").doesNotExist())
                .andExpect(jsonPath("$.data.designs[0].roundState").value("SALES_REVIEW"))
                .andExpect(jsonPath("$.data.designs[0].design.status").value("SALES_REVIEW"))
                .andExpect(jsonPath("$.data.designs[0].design.print.methodCode").value("SCREEN"))
                .andExpect(jsonPath("$.data.designs[0].design.print.maxColours").value(3))
                .andExpect(jsonPath("$.data.designs[0].design.print.overLimitPolicy").value("BLOCK"));
        // The customer's salesperson may read the design itself while it is with Sales; another salesperson may not
        // (F1: a single design is read within the Sales reach, as the round is).
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(status().isOk());
        asSales(otherSalesperson);
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(status().isNotFound());
        asSales(salesperson);

        // A stale version is not forwarded; the one Sales saw is, once.
        forward(again, version() - 1).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcomes[0].outcome").value("NOT_FORWARDED"));
        recorded.clear();
        forward(again, version()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcomes[0].outcome").value("FORWARDED"))
                .andExpect(jsonPath("$.data.round.designs[0].salesOutcome").value("FORWARDED"))
                .andExpect(jsonPath("$.data.round.designs[0].salesDecidedBy").value(salesperson.toString()));
        assertThat(recorded.matching(com.stockflow.contracts.DesignsForwardedForReview.class,
                e -> e.roundId().toString().equals(again))).singleElement()
                .satisfies(e -> assertThat(e.designIds()).containsExactly(UUID.fromString(design)));
        forward(again, version()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcomes[0].outcome").value("SKIPPED"))
                .andExpect(jsonPath("$.data.outcomes[0].errorCode").value("DESIGN_NOT_IN_SALES_REVIEW"));
        assertThat(decisions()).contains("SALES_FORWARDED");

        as(coordinator, true);
        assertThat(coordinatorQueue()).contains(again);
        mvc.perform(get("/api/v1/design-review-rounds/" + again)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.designs[0].design.status").value("PENDING_REVIEW"));
        decide(version(), true, null).andExpect(status().isOk());
        mvc.perform(get("/api/v1/design-review-rounds/" + again)).andExpect(jsonPath("$.data.closedAt").exists())
                .andExpect(jsonPath("$.data.designs[0].roundState").value("APPROVED"));

        // Approved after Sales forwarded it: the salesperson still reads it from their round (F5), the other does not.
        asSales(salesperson);
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));
        mvc.perform(get("/api/v1/design-sales-reviews/" + again)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.designs[0].roundState").value("APPROVED"))
                .andExpect(jsonPath("$.data.designs[0].design.status").value("APPROVED"));
        asSales(otherSalesperson);
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(status().isNotFound());
    }

    private long forwards() {
        return jdbc.queryForObject("SELECT count(*) FROM design.design_decision WHERE draft_id = ?::uuid "
                + "AND decision = 'SALES_FORWARDED'", Long.class, design);
    }

    @Test
    void twoSalesForwardingTheSameDesignAtOnceOneWinsAndTheOtherLosesCleanly() throws Exception {
        var owners = new com.stockflow.support.SalesOwners(context);
        UUID salesperson = owners.salesperson();
        owners.own(customerId, salesperson);
        UUID manager = SalesForwarding.manager(jdbc);
        UUID round = UUID.fromString(returnAndResubmit());
        var at = List.of(new com.stockflow.design.internal.service.DesignSalesReviewService.DesignAtVersion(
                UUID.fromString(design), version()));
        long forwardsBefore = forwards();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> {
                start.await();
                return salesReviews.forward(round, manager, at);
            });
            var second = pool.submit(() -> {
                start.await();
                return salesReviews.forward(round, salesperson, at);
            });
            start.countDown();
            List<String> outcomes = java.util.stream.Stream.of(first.get(60, java.util.concurrent.TimeUnit.SECONDS),
                            second.get(60, java.util.concurrent.TimeUnit.SECONDS))
                    .flatMap(List::stream)
                    .map(com.stockflow.design.internal.service.DesignSalesReviewService.ForwardOutcome::outcome)
                    .toList();
            assertThat(outcomes).as("one forwards, the other is refused or skipped - never a 500 or twice")
                    .containsOnlyOnce("FORWARDED").hasSize(2);
            assertThat(outcomes).filteredOn(o -> !"FORWARDED".equals(o)).singleElement()
                    .isIn("NOT_FORWARDED", "SKIPPED");
        } finally {
            pool.shutdownNow();
        }
        assertThat(forwards()).isEqualTo(forwardsBefore + 1);
        assertThat(jdbc.queryForObject("SELECT sales_decided_by FROM design.design_review_round_design "
                + "WHERE round_id = ? AND draft_id = ?::uuid", UUID.class, round, design)).isIn(manager, salesperson);
    }

    @Test
    void aReturnAtEitherStepNamesTheIssuesAndASuggestionTheCustomerTakesInOneClick() throws Exception {
        var option = anotherOption();
        String issues = "[{\"rule\":\"ON_SEAM\",\"surfaceCode\":\"BODY\",\"elementId\":\"logo\",\"note\":\"Dời vào\"},"
                + "{\"rule\":\"OTHER\"}]";
        as(coordinator, true);
        // A suggestion the template does not offer, or a method without its layout, is refused.
        mvc.perform(post("/api/v1/designs/" + design + "/reviews").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"approved\":false,\"notes\":\"x\","
                                + "\"suggestedPrintMethodCode\":\"GRAVURE\",\"suggestedPrintLayout\":\"ONE_SIDE\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/designs/" + design + "/reviews").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"approved\":false,\"notes\":\"x\","
                                + "\"suggestedPrintMethodCode\":\"" + option.methodCode() + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/designs/" + design + "/reviews").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"approved\":false,\"notes\":\"Logo nằm trên mép dán\","
                                + "\"issues\":" + issues + ",\"suggestedPrintMethodCode\":\"" + option.methodCode()
                                + "\",\"suggestedPrintLayout\":\"" + option.printLayout() + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DRAFT"));
        assertThat(jdbc.queryForList("SELECT i.rule || ':' || COALESCE(i.surface_code, '-') FROM "
                + "design.design_decision_issue i JOIN design.design_decision d ON d.id = i.decision_id "
                + "WHERE d.draft_id = ?::uuid ORDER BY i.position", String.class, design))
                .containsExactly("ON_SEAM:BODY", "OTHER:-");

        // The customer sees what to fix and the suggestion, and takes it.
        as(owner, false);
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lastReturn.decision").value("RETURNED"))
                .andExpect(jsonPath("$.data.lastReturn.notes").value("Logo nằm trên mép dán"))
                .andExpect(jsonPath("$.data.lastReturn.issues[0].rule").value("ON_SEAM"))
                .andExpect(jsonPath("$.data.lastReturn.issues[0].elementId").value("logo"))
                .andExpect(jsonPath("$.data.lastReturn.issues[1].surfaceCode").doesNotExist())
                .andExpect(jsonPath("$.data.lastReturn.suggestedPrintMethodCode").value(option.methodCode()))
                .andExpect(jsonPath("$.data.lastReturn.suggestedPrintLayout").value(option.printLayout()));
        mvc.perform(post("/api/v1/designs/" + design + "/print-choice").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"printMethodCode\":\"GRAVURE\","
                                + "\"printLayout\":\"ONE_SIDE\"}"))
                .andExpect(status().is4xxClientError());
        String checksum = data(mvc.perform(post("/api/v1/designs/" + design + "/print-choice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"printMethodCode\":\"" + option.methodCode()
                                + "\",\"printLayout\":\"" + option.printLayout() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.document.print.methodCode").value(option.methodCode()))
                .andExpect(jsonPath("$.data.document.print.layout").value(option.printLayout()))
                .andExpect(jsonPath("$.data.document.surfaces.BODY.elements[0].id").value("logo")))
                .get("checksum").asText();
        mvc.perform(get("/api/v1/designs/" + design))
                .andExpect(jsonPath("$.data.print.methodCode").value(option.methodCode()));
        // The files were rendered under the old method: rendered again, then submitted again, through Sales - laid out
        // as the new method lays a tapered cup out.
        PrintSurface page = PrintArtwork.RECT_MEDIAN.equals(option.taperedCupArtwork()) ? surface : fan;
        upload("CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8), checksum);
        upload("PRINT_READY", "print.pdf", "application/pdf",
                PrintReadyPdf.paperCup(page.flatWidth(), page.flatHeight()),
                checksum);
        upload("TECHNICAL_SPEC", "spec.pdf", "application/pdf", pdf(210, 297), checksum);
        String again = resubmit();

        // Sales return it in turn: its row closes RETURNED, the round with it.
        asSales(SalesForwarding.manager(jdbc));
        mvc.perform(post("/api/v1/design-sales-reviews/" + again + "/designs/" + design + "/return")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"notes\":\"Thiếu màu chuẩn\",\"issues\":"
                                + "[{\"rule\":\"COLOR_COUNT_EXCEEDED\"}],\"suggestedPrintMethodCode\":\"SCREEN\","
                                + "\"suggestedPrintLayout\":\"ONE_SIDE\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DRAFT"));
        mvc.perform(get("/api/v1/design-sales-reviews/" + again)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.designs[0].salesOutcome").value("RETURNED"))
                .andExpect(jsonPath("$.data.designs[0].outcome").value("RETURNED"))
                .andExpect(jsonPath("$.data.closedAt").exists());
        assertThat(decisions()).last().isEqualTo("SALES_RETURNED");
        as(owner, false);
        mvc.perform(get("/api/v1/designs/" + design))
                .andExpect(jsonPath("$.data.lastReturn.decision").value("SALES_RETURNED"))
                .andExpect(jsonPath("$.data.lastReturn.issues[0].rule").value("COLOR_COUNT_EXCEEDED"))
                .andExpect(jsonPath("$.data.lastReturn.suggestedPrintMethodCode").value("SCREEN"));
        // The coordinator never saw that round.
        as(coordinator, true);
        mvc.perform(get("/api/v1/design-review-rounds/" + again)).andExpect(status().isNotFound());
    }

    @Test
    void theCoordinatorConfirmsTheColoursAndPlatesWithinThePrintMethodsLimit() throws Exception {
        as(coordinator, true);
        String base = "/api/v1/designs/" + design + "/reviews";
        String approve = "{\"version\":" + version() + ",\"approved\":true,\"customerSku\":\"" + customerSku(design)
                + "\"" + com.stockflow.support.PlateChoices.member(jdbc, design);
        // SCREEN allows 3 colours and refuses more (BLOCK); a reason within the limit means nothing.
        mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON).content(approve + ",\"colourCount\":4}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_COLOUR_COUNT_EXCEEDED"));
        mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON)
                        .content(approve + ",\"colourCount\":2,\"overLimitReason\":\"khách đồng ý\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON)
                        .content(approve + ",\"colourCount\":2,\"plateCount\":5}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON)
                        .content(approve + ",\"colourCount\":2,\"plateCount\":3}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("APPROVED"));
        assertThat(jdbc.queryForMap("SELECT print_method_code, colour_count, plate_count, over_limit_reason FROM "
                + "design.design_snapshot WHERE draft_id = ?::uuid", design))
                .containsEntry("print_method_code", "SCREEN").containsEntry("colour_count", 2)
                .containsEntry("plate_count", 3).containsEntry("over_limit_reason", null);
    }

    /**
     * B2.0 (KE-HOACH 3.11.4): the coordinator chooses the plates in the approval. SCREEN makes its plates for every run,
     * so PER_RUN is the one choice; none, or another, is refused before anything is approved, and the SKU is born with
     * its set in the approval's transaction.
     */
    @Test
    void theApprovalChoosesThePlatesAndTheSkuIsBornWithItsSet() throws Exception {
        as(coordinator, true);
        java.math.BigDecimal screenPrice = com.stockflow.support.PlatePriceRows.general(jdbc, "SCREEN");
        mvc.perform(get("/api/v1/designs/" + design + "/plate-options")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.method.code").value("SCREEN"))
                .andExpect(jsonPath("$.data.method.plateReuse").value("PER_RUN"))
                .andExpect(jsonPath("$.data.allowed[0]").value("PER_RUN"))
                .andExpect(jsonPath("$.data.unitPrice").value(screenPrice.intValueExact()))
                .andExpect(jsonPath("$.data.refused.NEW").value("PER_RUN_METHOD"));
        String base = "/api/v1/designs/" + design + "/reviews";
        String approve = "{\"version\":" + version() + ",\"approved\":true,\"customerSku\":\"" + customerSku(design)
                + "\"";
        mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON).content(approve + "}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("PLATE_CHOICE_REQUIRED"));
        mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON)
                        .content(approve + ",\"plateChoice\":{\"kind\":\"NEW\"}}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("PLATE_CHOICE_NOT_ALLOWED"));
        assertThat(decisions()).doesNotContain("APPROVED");

        mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON)
                        .content(approve + ",\"plateChoice\":{\"kind\":\"PER_RUN\"}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("APPROVED"));
        assertThat(jdbc.queryForMap("""
                SELECT s.method_code, s.plate_reuse, s.status, s.cause, s.unit_price, s.entered_by,
                       s.cost = s.unit_price * n.plate_count AS priced_by_its_plates,
                       p.sku, s.origin_snapshot_id = c.design_snapshot_id AS from_snapshot
                  FROM ordering.plate_set s
                  JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
                  JOIN product.customer_skus c ON c.id = p.customer_sku_id
                  JOIN design.design_snapshot n ON n.id = c.design_snapshot_id
                 WHERE c.sku = ?""", customerSku(design)))
                .containsEntry("method_code", "SCREEN").containsEntry("plate_reuse", "PER_RUN")
                .containsEntry("status", "IN_USE").containsEntry("cause", "PER_RUN")
                .containsEntry("unit_price", screenPrice).containsEntry("priced_by_its_plates", true)
                .containsEntry("entered_by", coordinator).containsEntry("from_snapshot", true);
        mvc.perform(get("/api/v1/designs/" + design + "/plate-options")).andExpect(status().isNotFound());
    }

    // ---- B2.8 T2 through the real approval: a revision reusing its parent's plates (SOAT-CODE-5 F6) ----------------

    /**
     * B2.8 T2 as changed by the quote rework (D17): the setup's design, returned and switched to FLEXO (kept plates;
     * allowed on one side for this variant by an exception of the test's own), revises a SKU whose set of kept plates
     * is not made yet; approved with "reuse the parent's plates" while the parent's cost sheet is in force, the new SKU
     * prints with the parent's set but is born with no cost sheet: a SKU's cost now comes from a pricing request's
     * line, never from a copy of another SKU's sheet.
     */
    @Test
    void aRevisionApprovedReusingItsParentsPlatesGetsNoCopiedCostSheet() throws Exception {
        LocalDate today = LocalDate.now(com.stockflow.common.domain.BusinessCalendar.ZONE);
        Revision revision = approveRevisionReusingParentPlates(today.minusDays(10), today.plusDays(12), true);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.sku_cost_sheet WHERE sku = ?", Long.class,
                revision.sku())).as("nothing copied from the parent").isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.sku_cost_sheet WHERE id = ?", String.class,
                revision.parentSheet())).as("the parent's sheet untouched").isEqualTo("ACTIVE");
    }

    private record Revision(String sku, String parentSku, UUID parentSheet, UUID parentSet, UUID accountant) {
    }

    /**
     * Returns the setup's design, switches it to FLEXO on one side, makes it revise a new SKU of the same customer whose
     * kept plates are not made yet and whose cost sheet runs {@code from} .. {@code until} (with a band when
     * {@code banded}), puts it in an open quote request of its project, has it forwarded and approves it reusing the
     * parent's plates.
     */
    private Revision approveRevisionReusingParentPlates(LocalDate from, LocalDate until, boolean banded)
            throws Exception {
        UUID accountant = new com.stockflow.support.StaffFixtures(jdbc, tx, entityManager).staff("ACCOUNTANT");
        com.stockflow.support.CustomerSkuRows.Issued parent = com.stockflow.support.CustomerSkuRows.issueApproved(jdbc,
                tx, entityManager, customerId, 50);
        UUID parentSet = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, parent.id()));
        UUID parentSheet = com.stockflow.support.CostSheetRows.sheet(jdbc, tx, parent.sku(), accountant, from, until,
                new long[][] {{1, 1500}});
        if (banded) {
            tx.executeWithoutResult(s -> jdbc.update("""
                    INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent,
                        target_markup_percent, reason, set_by, set_at)
                    VALUES (?, ?, 12, 35, 'khách lớn', ?, NOW())""", UUID.randomUUID(), parentSheet, accountant));
        }
        // FLEXO keeps its plates; the paper cup offers it all round only, so this variant allows it on one side, with
        // the frame and margins SCREEN has there - the print file of the setup fits it as it is.
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO product.print_variant_rules (id, variant_id, "
                + "print_method_id, print_layout, allowed, frame_width_mm, safe_top_mm, safe_bottom_mm, safe_side_mm, "
                + "bleed_mm, reason, created_by) SELECT ?, ?, id, 'ONE_SIDE', TRUE, 60, 3, 3, 3, 3, 'test', 'test' "
                + "FROM product.print_methods WHERE code = 'FLEXO'", UUID.randomUUID(), variantId));

        as(coordinator, true);
        decide(version(), false, "In flexo").andExpect(status().isOk());
        as(owner, false);
        String checksum = data(mvc.perform(post("/api/v1/designs/" + design + "/print-choice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"printMethodCode\":\"FLEXO\","
                                + "\"printLayout\":\"ONE_SIDE\"}"))
                .andExpect(status().isOk())).get("checksum").asText();
        upload("CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8), checksum);
        upload("PRINT_READY", "print.pdf", "application/pdf",
                PrintReadyPdf.paperCup(fan.flatWidth(), fan.flatHeight()), checksum);
        upload("TECHNICAL_SPEC", "spec.pdf", "application/pdf", pdf(210, 297), checksum);
        String again = resubmit();
        SalesForwarding.forwardAll(salesReviews, jdbc, again);
        UUID request = UUID.randomUUID();
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE design.design_draft SET parent_snapshot_id = ? WHERE id = ?::uuid", parent.snapshotId(),
                    design);
            jdbc.update("""
                    INSERT INTO design.design_project_quote_request (id, project_id, requested_by,
                        desired_delivery_date, status, created_at)
                    VALUES (?, ?::uuid, ?, ?, 'OPEN', NOW())""", request, projectId, owner,
                    LocalDate.now().plusDays(30));
            jdbc.update("INSERT INTO design.design_project_quote_request_line (request_id, draft_id, cartons) "
                    + "VALUES (?, ?::uuid, 10)", request, design);
        });

        as(coordinator, true);
        mvc.perform(get("/api/v1/designs/" + design + "/plate-options")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed[1]").value("REUSE_PARENT"));
        String sku = customerSku(design);
        mvc.perform(post("/api/v1/designs/" + design + "/reviews").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version() + ",\"approved\":true,\"customerSku\":\"" + sku
                                + "\",\"plateChoice\":{\"kind\":\"REUSE_PARENT\"}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("APPROVED"));
        assertThat(jdbc.queryForObject("""
                SELECT p.plate_set_id FROM ordering.plate_set_sku p WHERE p.sku = ?""", UUID.class, sku))
                .as("the revision prints with its parent's set").isEqualTo(parentSet);
        return new Revision(sku, parent.sku(), parentSheet, parentSet, accountant);
    }

    /** Plan §10.1 V1: the effective print rule moved after the files were rendered - they are outdated at both steps. */
    @Test
    void aChangeOfThePrintRuleOutdatesTheFilesAtSalesAndAtApproval() throws Exception {
        String again = returnAndResubmit();
        // The variant's screen rule of the setup now allows 2 colours: the effective rule moved.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.print_variant_rules SET max_colours = 2 "
                + "WHERE variant_id = ? AND print_layout = 'ONE_SIDE' AND print_method_id = "
                + "(SELECT id FROM product.print_methods WHERE code = 'SCREEN')", variantId));
        asSales(SalesForwarding.manager(jdbc));
        forward(again, version()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcomes[0].outcome").value("NOT_FORWARDED"))
                .andExpect(jsonPath("$.data.outcomes[0].errorCode").value("DESIGN_FILES_OUTDATED"));
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.status").value("SALES_REVIEW"));
        // The customer reads the same word on their own files.
        as(owner, false);
        filesSay(true);
    }

    /** Every submitted file the list tells about says whether an approval would refuse it as outdated. */
    private void filesSay(boolean outdated) throws Exception {
        JsonNode files = data(mvc.perform(get("/api/v1/designs/" + design + "/artifacts")).andExpect(status().isOk()));
        assertThat(java.util.stream.StreamSupport.stream(files.spliterator(), false)
                .filter(file -> file.has("outdated")).map(file -> file.get("outdated").asBoolean()))
                .hasSize(3).containsOnly(outdated);
    }

    @Test
    void aChangeOfThePrintRuleAfterForwardingOutdatesTheFilesAtApproval() throws Exception {
        // The variant's screen rule of the setup now allows 2 colours: the effective rule moved.
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.print_variant_rules SET max_colours = 2 "
                + "WHERE variant_id = ? AND print_layout = 'ONE_SIDE' AND print_method_id = "
                + "(SELECT id FROM product.print_methods WHERE code = 'SCREEN')", variantId));
        as(coordinator, true);
        decide(version(), true, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_FILES_OUTDATED"));
        assertThat(decisions()).doesNotContain("APPROVED");
    }

    @Test
    void aSubmissionCarriesTheImageRightsCommitment() throws Exception {
        as(coordinator, true);
        mvc.perform(get("/api/v1/design-review-rounds/" + round))
                .andExpect(jsonPath("$.data.imageRightsTerms").value("IMAGE-RIGHTS/1"));
        decide(version(), false, "Gửi lại").andExpect(status().isOk());
        as(owner, false);
        mvc.perform(post("/api/v1/design-projects/" + projectId + "/review-rounds")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"designs\":[{\"id\":\"" + design + "\",\"version\":" + version() + "}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("imageRightsConfirmed"));
        mvc.perform(post("/api/v1/design-projects/" + projectId + "/review-rounds")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"imageRightsConfirmed\":false,\"designs\":[{\"id\":\"" + design + "\",\"version\":"
                                + version() + "}]}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(jsonPath("$.data.status").value("DRAFT"));
    }

    private ResultActions withdraw(long version) throws Exception {
        return mvc.perform(post("/api/v1/designs/" + design + "/withdrawal").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + "}"));
    }

    @Test
    void theCustomerWithdrawsADesignWaitingForSalesAndTheRoundClosesWithdrawn() throws Exception {
        // Forwarded already (the setup's round): the coordinator's to decide, not the customer's to take back.
        as(owner, false);
        withdraw(version()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_IN_SALES_REVIEW"));

        String again = returnAndResubmit();
        // Anyone but the owner is answered as if the design did not exist; a stale version is a conflict.
        as(UUID.randomUUID(), false);
        withdraw(version()).andExpect(status().isNotFound());
        as(owner, false);
        withdraw(version() - 1).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CONFLICT"));

        withdraw(version()).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("DRAFT"));
        assertThat(jdbc.queryForMap("SELECT outcome, sales_outcome, decided_at FROM design.design_review_round_design "
                + "WHERE round_id = ?::uuid AND draft_id = ?::uuid", again, design))
                .containsEntry("outcome", "WITHDRAWN").containsEntry("sales_outcome", null)
                .extractingByKey("decided_at").isNotNull();
        assertThat(decisions()).last().isEqualTo("WITHDRAWN");
        // Its only design withdrawn, the round is closed as after any other last decision.
        assertThat(jdbc.queryForObject("SELECT closed_at IS NOT NULL FROM design.design_review_round WHERE id = ?::uuid",
                Boolean.class, again)).isTrue();
        // Once withdrawn it is a draft: a second withdrawal, or a Sales forward, finds nothing waiting.
        withdraw(version()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_IN_SALES_REVIEW"));

        // Sales see the round decided, the design withdrawn and not shown (it is its owner's draft again).
        UUID manager = SalesForwarding.manager(jdbc);
        asSales(manager);
        mvc.perform(get("/api/v1/design-sales-reviews/" + again)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.closedAt").exists())
                .andExpect(jsonPath("$.data.designs[0].outcome").value("WITHDRAWN"))
                .andExpect(jsonPath("$.data.designs[0].salesOutcome").doesNotExist())
                .andExpect(jsonPath("$.data.designs[0].roundState").value("WITHDRAWN"))
                .andExpect(jsonPath("$.data.designs[0].design").doesNotExist());
        assertThat(data(mvc.perform(get("/api/v1/design-sales-reviews").param("status", "WAITING")))
                .get("items").findValuesAsText("id")).doesNotContain(again);
        forward(again, version()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outcomes[0].outcome").value("SKIPPED"));

        // Submitted again, it waits for Sales in a new round, like any draft.
        String third = resubmit();
        assertThat(third).isNotEqualTo(again);
    }

    @Test
    void aWithdrawalAndASalesForwardAtOnceOneWinsAndTheOtherIsRefusedCleanly() throws Exception {
        UUID manager = SalesForwarding.manager(jdbc);
        UUID round = UUID.fromString(returnAndResubmit());
        long seen = version();
        var at = List.of(new com.stockflow.design.internal.service.DesignSalesReviewService.DesignAtVersion(
                UUID.fromString(design), seen));
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var forwarding = pool.submit(() -> {
                start.await();
                return salesReviews.forward(round, manager, at).getFirst().outcome();
            });
            var withdrawing = pool.submit(() -> {
                start.await();
                try {
                    withdrawals.withdraw(UUID.fromString(design), owner, seen);
                    return "WITHDRAWN";
                } catch (com.stockflow.common.error.BusinessException refused) {
                    return refused.errorCode().name();
                }
            });
            start.countDown();
            String forwarded = forwarding.get(60, java.util.concurrent.TimeUnit.SECONDS);
            String withdrawn = withdrawing.get(60, java.util.concurrent.TimeUnit.SECONDS);
            if ("FORWARDED".equals(forwarded)) {
                assertThat(withdrawn).as("forwarded first: the customer may no longer take it back")
                        .isEqualTo("DESIGN_NOT_IN_SALES_REVIEW");
            } else {
                assertThat(withdrawn).as("one of the two wins").isEqualTo("WITHDRAWN");
                assertThat(forwarded).isIn("NOT_FORWARDED", "SKIPPED");
            }
        } finally {
            pool.shutdownNow();
        }
        var row = jdbc.queryForMap("SELECT outcome, sales_outcome FROM design.design_review_round_design "
                + "WHERE round_id = ? AND draft_id = ?::uuid", round, design);
        String status = jdbc.queryForObject("SELECT status FROM design.design_draft WHERE id = ?::uuid", String.class,
                design);
        if ("FORWARDED".equals(row.get("sales_outcome"))) {
            assertThat(row.get("outcome")).isNull();
            assertThat(status).isEqualTo("PENDING_REVIEW");
        } else {
            assertThat(row).containsEntry("outcome", "WITHDRAWN").containsEntry("sales_outcome", null);
            assertThat(status).isEqualTo("DRAFT");
        }
    }
}
