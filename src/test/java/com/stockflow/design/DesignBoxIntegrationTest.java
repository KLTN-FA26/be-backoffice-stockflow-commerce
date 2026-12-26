package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.UploadInspection;
import com.stockflow.design.internal.service.DesignSalesReviewService;
import com.stockflow.inventory.api.UomConversionDraft;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.product.api.CreateProductCommand;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.TaxClass;
import com.stockflow.product.internal.service.ProductVariantService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateChoices;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.SalesForwarding;
import com.stockflow.support.TemplateModelFiles;
import jakarta.persistence.EntityManager;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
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
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A paper box designed on its six faces, over HTTP, from the template to the approved files (owner decision
 * 2026-12-26): the lid and the base carry artwork like the walls, the print file has a page for each face, the approval
 * freezes the box and the production instruction names every face it prints. And the boxes sold until then, whose
 * template knew only the four walls: a design begun on one goes on as it was when a six-face template takes its place.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@AutoConfigureMockMvc
class DesignBoxIntegrationTest {

    private static final double BLEED_MM = 3;
    private static final double PT = 72 / 25.4;

    @Autowired MockMvc mvc;
    @Autowired ProductService products;
    @Autowired ProductVariantService variants;
    @Autowired PrintConfigs printConfigs;
    @Autowired UomConversionService units;
    @Autowired DesignSalesReviewService salesReviews;
    @Autowired FileStorage storage;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @MockitoBean UploadInspection inspection;
    @MockitoBean CurrentUserProvider users;

    private UUID staff;
    private UUID owner;
    private UUID productId;
    private String sku;
    private String templatesBase;
    private String project;

    @BeforeEach
    void aBoxProductAndACustomerWithAProject() throws Exception {
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        as(staff, false);
        String code = "HOP-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT);
        productId = products.create(new CreateProductCommand(code, "Hộp bánh", null, "Hộp", null, TaxClass.STANDARD,
                List.of())).productId();
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE product.products SET status = 'PUBLISHED', published_at = NOW() WHERE id = ?",
                    productId);
            jdbc.update("UPDATE product.variants SET status = 'PUBLISHED', published_at = NOW(), published_by = 'qa' "
                    + "WHERE product_id = ?", productId);
        });
        var variant = variants.list(productId, 0, 1).items().getFirst();
        sku = variant.sku();
        templatesBase = "/api/v1/products/" + productId + "/variants/" + variant.id() + "/customization-templates";
        units.add(new Sku(sku), new UomConversionDraft("CARTON", 50, new BigDecimal("4.2"), new BigDecimal("60"),
                new BigDecimal("40"), new BigDecimal("35"), true));
        owner = tx.execute(s -> {
            UUID user = ReferenceRows.user(entityManager);
            UUID customer = ReferenceRows.customer(entityManager);
            jdbc.update("UPDATE customer.customer SET user_id = ?, tax_code = ? WHERE id = ?", user,
                    Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000_000L,
                            9_999_999_999L)), customer);
            return user;
        });
        as(owner, false);
        project = data(mvc.perform(post("/api/v1/design-projects").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Tiệm bánh\"}")).andExpect(status().isCreated())).get("id").asText();
    }

    // ---- fixtures ----

    /** The box by its outer sizes, all six faces printed. */
    private static final String SIX_FACES = "\"model\":{\"kind\":\"parametric-box\",\"widthMm\":200,\"depthMm\":150,"
            + "\"heightMm\":80,\"material\":\"kraft-white\"},\"printAreas\":[" + areas("TOP", "Mặt nắp", "FRONT",
            "Mặt trước", "BACK", "Mặt sau", "LEFT", "Mặt trái", "RIGHT", "Mặt phải", "BOTTOM", "Mặt đáy") + "]";
    /** The same box as it was entered before: a bag with no fold, its four walls printed. */
    private static final String FOUR_WALLS = "\"model\":{\"kind\":\"parametric-bag\",\"widthMm\":200,\"gussetMm\":150,"
            + "\"heightMm\":80,\"topFoldMm\":0,\"bottomMarginMm\":0,\"material\":\"kraft-white\"},\"printAreas\":["
            + areas("FRONT", "Mặt trước", "BACK", "Mặt sau", "LEFT", "Mặt trái", "RIGHT", "Mặt phải") + "]";

    private static String areas(String... codesAndNames) {
        List<String> areas = new ArrayList<>();
        for (int i = 0; i + 1 < codesAndNames.length; i += 2) {
            areas.add("{\"code\":\"" + codesAndNames[i] + "\",\"name\":\"" + codesAndNames[i + 1] + "\"}");
        }
        return String.join(",", areas);
    }

    private void as(UUID user, boolean reviewer) {
        Set<PermissionCode> permissions = reviewer ? Set.of(PermissionCode.of("design-designs", Action.APPROVE),
                PermissionCode.of("design-designs", Action.READ)) : Set.of();
        when(users.current()).thenReturn(Optional.of(new CurrentUser(user, "test-" + user, Set.of(), permissions,
                DataScope.ALL, Set.of())));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    /** A template of {@code model} saved with its file and offered to customers; its print areas. */
    private List<PrintArea> activeTemplate(String code, String model) throws Exception {
        as(staff, false);
        JsonNode template = data(mvc.perform(TemplateModelFiles.create(templatesBase, "{\"code\":\"" + code
                + "\",\"name\":\"Hộp bánh M\",\"allowedFileFormats\":[\"image/png\"],\"maxFileSizeMb\":20," + model
                + "}")).andExpect(status().isCreated()));
        String id = template.get("templateId").asText();
        mvc.perform(post(templatesBase + "/" + id + "/activation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + template.get("version") + "}")).andExpect(status().isOk());
        as(owner, false);
        return printConfigs.byId(UUID.fromString(id)).orElseThrow().printAreas();
    }

    private ResultActions start(String templateCode) throws Exception {
        return mvc.perform(post("/api/v1/designs/mine").contentType(MediaType.APPLICATION_JSON)
                .content("{\"productId\":\"" + productId + "\",\"sku\":\"" + sku + "\",\"templateCode\":\""
                        + templateCode + "\",\"name\":\"Hộp quán A\",\"projectId\":\"" + project + "\"}"));
    }

    private String started(String templateCode) throws Exception {
        return data(start(templateCode).andExpect(status().isCreated())).get("id").asText();
    }

    private long version(String design) {
        return jdbc.queryForObject("SELECT version FROM design.design_draft WHERE id = ?::uuid", Long.class, design);
    }

    private static byte[] png(int width, int height) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    private String uploadedLogo(String design) throws Exception {
        return data(mvc.perform(multipart("/api/v1/designs/" + design + "/assets")
                .file(new MockMultipartFile("file", "logo.png", "image/png", png(1200, 1200))))
                .andExpect(status().isCreated())).get("assetId").asText();
    }

    /** The logo 30 mm wide in the middle of every area, printed by offset in {@code layout}; the layout's checksum. */
    private String layOut(String design, String templateCode, String layout, List<PrintArea> areas, String logo)
            throws Exception {
        String surfaces = areas.stream().map(area -> "\"" + area.code() + "\":{\"background\":{\"kind\":\"none\"},"
                + "\"elements\":[{\"id\":\"logo-" + area.code().toLowerCase(Locale.ROOT) + "\",\"type\":\"image\","
                + "\"inks\":[],\"tone\":\"flat\",\"assetId\":\"" + logo + "\",\"naturalWidthPx\":1200,"
                + "\"naturalHeightPx\":1200,\"widthMm\":30,\"heightMm\":30,\"placement\":{\"u\":" + area.widthMm() / 2
                + ",\"v\":" + area.heightMm() / 2 + ",\"rotationDeg\":0,\"scale\":1}}]}")
                .collect(Collectors.joining(","));
        return data(mvc.perform(put("/api/v1/designs/" + design + "/document").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version(design) + ",\"document\":{\"schemaVersion\":2,\"templateCode\":\""
                        + templateCode + "\",\"sku\":\"" + sku + "\",\"print\":{\"methodCode\":\"OFFSET\",\"layout\":\""
                        + layout + "\",\"underbase\":false,\"inks\":[]},\"surfaces\":{" + surfaces + "}}}"))
                .andExpect(status().isOk())).get("checksum").asText();
    }

    private void render(String design, byte[] printFile, String checksum) throws Exception {
        upload(design, "CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8), checksum);
        upload(design, "PRINT_READY", "print.pdf", "application/pdf", printFile, checksum);
        upload(design, "TECHNICAL_SPEC", "spec.pdf", "application/pdf", PrintReadyPdf.bled(210, 297, 0), checksum);
    }

    private void upload(String design, String role, String name, String type, byte[] bytes, String checksum)
            throws Exception {
        mvc.perform(multipart("/api/v1/designs/" + design + "/artifacts")
                        .file(new MockMultipartFile("file", name, type, bytes))
                        .param("role", role).param("documentChecksum", checksum))
                .andExpect(status().isCreated());
    }

    private ResultActions submit(String design) throws Exception {
        return mvc.perform(post("/api/v1/design-projects/" + project + "/review-rounds")
                .contentType(MediaType.APPLICATION_JSON).content("{\"imageRightsConfirmed\":true,\"designs\":["
                        + "{\"id\":\"" + design + "\",\"version\":" + version(design) + "}]}"));
    }

    private void approve(String design) throws Exception {
        SalesForwarding.forwardRoundOf(salesReviews, jdbc, design);
        as(staff, true);
        mvc.perform(post("/api/v1/designs/" + design + "/reviews").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version(design) + ",\"approved\":true,\"customerSku\":\"" + sku + "-"
                                + design.substring(design.length() - 12).toUpperCase(Locale.ROOT) + "\""
                                + PlateChoices.member(jdbc, design) + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("APPROVED"));
        as(owner, false);
    }

    private PDDocument file(String design, String role) throws Exception {
        String key = jdbc.queryForObject("SELECT storage_key FROM design.design_artifact WHERE draft_id = ?::uuid "
                + "AND artifact_role = ? ORDER BY created_at DESC LIMIT 1", String.class, design, role);
        try (var in = storage.download(key)) {
            return Loader.loadPDF(in.readAllBytes());
        }
    }

    private static List<String> texts(JsonNode rows, String field) {
        List<String> texts = new ArrayList<>();
        rows.forEach(row -> texts.add(row.get(field).asText()));
        return texts;
    }

    // ---- the box ----

    @Test
    void aBoxIsDrawnOnAllSixFacesAndApprovedWithAPageForEach() throws Exception {
        List<PrintArea> faces = activeTemplate("HOP-M", SIX_FACES);
        assertThat(faces).extracting(PrintArea::code)
                .containsExactly("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM");
        String design = started("HOP-M");
        String logo = uploadedLogo(design);
        String checksum = layOut(design, "HOP-M", "FULL_WRAP", faces, logo);

        // The file the studio drew for the four walls alone is not this box's.
        render(design, PrintReadyPdf.faces(faces.subList(1, 5), BLEED_MM), checksum);
        submit(design).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.details.designs[0].issues[0].rule").value("PRINT_FILE_INVALID"));

        render(design, PrintReadyPdf.faces(faces, BLEED_MM), checksum);
        submit(design).andExpect(status().isCreated());
        approve(design);

        JsonNode snapshot = data(mvc.perform(get("/api/v1/designs/" + design + "/snapshot"))
                .andExpect(status().isOk()));
        assertThat(snapshot.get("document").get("surfaces").size()).isEqualTo(6);
        assertThat(snapshot.get("print").get("layout").asText()).isEqualTo("FULL_WRAP");
        // The approved box is what the customer opens again, whatever becomes of the template.
        JsonNode frozen = data(mvc.perform(get("/api/v1/designs/" + design + "/template")).andExpect(status().isOk()));
        assertThat(frozen.get("model").get("kind").asText()).isEqualTo("parametric-box");
        assertThat(frozen.get("model").get("depthMm").asDouble()).isEqualTo(150);
        assertThat(texts(frozen.get("printAreas"), "code"))
                .containsExactly("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM");

        try (PDDocument print = file(design, "PRINT_READY")) {
            assertThat(print.getNumberOfPages()).isEqualTo(6);
            for (int i = 0; i < 6; i++) {
                assertThat((double) print.getPage(i).getTrimBox().getWidth()).as(faces.get(i).code())
                        .isCloseTo(faces.get(i).widthMm() * PT, within(0.01));
                assertThat((double) print.getPage(i).getBleedBox().getHeight()).as(faces.get(i).code())
                        .isCloseTo((faces.get(i).heightMm() + 2 * BLEED_MM) * PT, within(0.01));
            }
        }
        try (PDDocument sheet = file(design, "PRODUCTION_INSTRUCTION")) {
            assertThat(new PDFTextStripper().getText(sheet)).contains("cả sáu mặt", "Mặt nắp", "Mặt trước", "Mặt sau",
                    "Mặt trái", "Mặt phải", "Mặt đáy");
        }
    }

    @Test
    void aLidAloneIsPrintedAndNothingElseOfTheBoxIs() throws Exception {
        List<PrintArea> faces = activeTemplate("HOP-M", SIX_FACES);
        String design = started("HOP-M");
        String logo = uploadedLogo(design);

        // Artwork on the front under "the lid": the face is not printed, so the design is refused on it.
        render(design, PrintReadyPdf.faces(faces, BLEED_MM),
                layOut(design, "HOP-M", "ONE_SIDE", faces.subList(0, 2), logo));
        JsonNode refused = json.readTree(submit(design).andExpect(status().isUnprocessableEntity()).andReturn()
                .getResponse().getContentAsString());
        assertThat(refused.get("details").get("designs").get(0).get("issues")).singleElement().satisfies(issue -> {
            assertThat(issue.get("rule").asText()).isEqualTo("SURFACE_NOT_IN_LAYOUT");
            assertThat(issue.toString()).contains("FRONT");
        });

        render(design, PrintReadyPdf.faces(faces, BLEED_MM),
                layOut(design, "HOP-M", "ONE_SIDE", faces.subList(0, 1), logo));
        submit(design).andExpect(status().isCreated());
        approve(design);
        try (PDDocument sheet = file(design, "PRODUCTION_INSTRUCTION")) {
            assertThat(new PDFTextStripper().getText(sheet)).contains("mặt nắp").doesNotContain("cả sáu mặt");
        }
    }

    @Test
    void aDesignBegunOnTheFourWallsGoesOnWhenTheSixFaceTemplateTakesItsPlace() throws Exception {
        List<PrintArea> walls = activeTemplate("HOP-CU", FOUR_WALLS);
        String approved = started("HOP-CU");
        render(approved, PrintReadyPdf.faces(walls, BLEED_MM),
                layOut(approved, "HOP-CU", "FULL_WRAP", walls, uploadedLogo(approved)));
        submit(approved).andExpect(status().isCreated());
        approve(approved);
        String draft = started("HOP-CU");
        String logo = uploadedLogo(draft);
        layOut(draft, "HOP-CU", "TWO_SIDES", walls.subList(0, 2), logo);

        activeTemplate("HOP-M", SIX_FACES);

        // Every design keeps the box it was drawn on: the approved one as frozen, the draft on the retired template.
        for (String design : List.of(approved, draft)) {
            JsonNode template = data(mvc.perform(get("/api/v1/designs/" + design + "/template"))
                    .andExpect(status().isOk()));
            assertThat(template.get("code").asText()).isEqualTo("HOP-CU");
            assertThat(template.get("model").get("kind").asText()).isEqualTo("parametric-bag");
            assertThat(texts(template.get("printAreas"), "code")).containsExactly("FRONT", "BACK", "LEFT", "RIGHT");
        }
        mvc.perform(get("/api/v1/designs/" + draft + "/template")).andExpect(jsonPath("$.data.active").value(false))
                .andExpect(jsonPath("$.data.designable").value(true));
        // The draft is still drawn, sent and approved on its four walls.
        render(draft, PrintReadyPdf.faces(walls, BLEED_MM),
                layOut(draft, "HOP-CU", "TWO_SIDES", walls.subList(0, 2), logo));
        submit(draft).andExpect(status().isCreated());
        approve(draft);

        // A new design is a six-face one, and the approved one has nothing to be revised on: a new design is.
        start("HOP-CU").andExpect(status().isNotFound());
        assertThat(texts(data(mvc.perform(get("/api/v1/designs/" + started("HOP-M") + "/template"))
                .andExpect(status().isOk())).get("printAreas"), "code"))
                .containsExactly("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM");
        mvc.perform(post("/api/v1/designs/" + approved + "/revisions")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_NOT_FOUND"));
    }
}
