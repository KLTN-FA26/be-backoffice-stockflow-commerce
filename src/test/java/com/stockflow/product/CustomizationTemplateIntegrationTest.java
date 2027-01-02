package com.stockflow.product;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.catalog.internal.service.CatalogProjectionService;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.storage.UploadInspection;
import com.stockflow.product.api.CreateProductCommand;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.api.TaxClass;
import com.stockflow.product.internal.service.ProductVariantService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TemplateModelFiles;
import jakarta.persistence.EntityManager;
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
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Customization templates through HTTP (kltn-docs 01 §4.10): the print areas computed from the model, the refusals a
 * Sales Manager meets, the {@code .glb} saved with the measurements generated from it, one active template per
 * variant, the reference die-line, and the storefront's P2 reading the active template of a published product.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@AutoConfigureMockMvc
class CustomizationTemplateIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ProductService products;
    @Autowired ProductVariantService variants;
    @Autowired PrintConfigs printConfigs;
    @Autowired PrintMethods printMethods;
    @Autowired CatalogProjectionService projection;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @MockitoBean UploadInspection inspection;
    @MockitoBean CurrentUserProvider users;

    private UUID productId;
    private UUID variantId;
    private String sku;
    private String base;

    @BeforeEach
    void customizableProduct() {
        UUID editor = tx.execute(s -> ReferenceRows.user(entityManager));
        when(users.current()).thenReturn(Optional.of(new CurrentUser(editor, "test-" + editor, Set.of(), Set.of(),
                DataScope.ALL, Set.of())));
        ProductSummary created = create(ProductKind.CUSTOMIZABLE);
        productId = created.productId();
        var variant = variants.list(productId, 0, 1).items().getFirst();
        variantId = variant.id();
        sku = variant.sku();
        base = "/api/v1/products/" + productId + "/variants/" + variantId + "/customization-templates";
    }

    private ProductSummary create(ProductKind kind) {
        String suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        return products.create(new CreateProductCommand("TPL-" + suffix, "Ly giấy 12oz", null,
                "Ly", null, TaxClass.STANDARD, List.of()));
    }

    private static String cup(String code, String areaName, Long version) {
        return "{" + (code == null ? "" : "\"code\":\"" + code + "\",") + "\"name\":\"Ly 12oz - thân ly\","
                + "\"allowedFileFormats\":[\"image/png\",\"image/jpeg\",\"image/png\"],\"maxFileSizeMb\":20,"
                + "\"model\":{\"kind\":\"parametric-cup\",\"topDiameterMm\":90,\"bottomDiameterMm\":60,"
                + "\"heightMm\":110,\"rimMm\":3,\"bandTopOffsetMm\":6,\"bandBottomOffsetMm\":8,"
                + "\"material\":\"paper-white\"},"
                + "\"printAreas\":[{\"code\":\"BODY\",\"name\":\"" + areaName + "\"}]" + (version == null ? "" : ",\"version\":" + version) + "}";
    }

    private JsonNode data(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    /** {@code POST base} with the template's {@code .glb}, each print area on its {@code print:<code>} mesh. */
    private org.springframework.test.web.servlet.ResultActions createWithFile(String templateJson) throws Exception {
        return mvc.perform(TemplateModelFiles.create(base, templateJson));
    }

    private org.springframework.test.web.servlet.ResultActions updateJson(String id, String templateJson)
            throws Exception {
        return mvc.perform(put(base + "/" + id).contentType(MediaType.APPLICATION_JSON).content(templateJson));
    }

    private org.springframework.test.web.servlet.ResultActions activate(String id, long version) throws Exception {
        return mvc.perform(post(base + "/" + id + "/activation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + "}"));
    }

    @Test
    void aCupTemplateIsCreatedInactiveWithItsWallComputedFromTheModelAndItsFile() throws Exception {
        JsonNode created = data(createWithFile(cup("CUP12-BODY", "Thân ly", null))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.active").value(false))
                .andExpect(jsonPath("$.data.minDpi").value(300))
                .andExpect(jsonPath("$.data.printColor").doesNotExist())
                .andExpect(jsonPath("$.data.allowedFileFormats.length()").value(2))
                .andExpect(jsonPath("$.data.model.kind").value("parametric-cup"))
                .andExpect(jsonPath("$.data.printAreas[0].code").value("BODY"))
                .andExpect(jsonPath("$.data.printAreas[0].shape.type").value("annular-sector"))
                .andExpect(jsonPath("$.data.printAreas[0].uvMapping.meshPart").value("body"))
                .andExpect(jsonPath("$.data.model3d.hasFile").value(true))
                .andExpect(jsonPath("$.data.model3d.fileName").value("model.glb"))
                .andExpect(jsonPath("$.data.model3d.surfaces[0].printAreaCode").value("BODY"))
                .andExpect(jsonPath("$.data.model3d.surfaces[0].meshName").value("print:BODY")));

        JsonNode wall = created.get("printAreas").get(0);
        assertThat(wall.get("shape").get("innerRadiusMm").asDouble()).isCloseTo(230.04, within(0.005));
        assertThat(wall.get("shape").get("sweepRad").asDouble()).isCloseTo(0.84894, within(0.000005));
        assertThat(wall.get("widthMm").asDouble()).isCloseTo(269.39, within(0.005));
        assertThat(created.get("model3d").get("fileChecksum").asText()).hasSize(64);
        assertThat(printConfigs.ofVariant(sku, "CUP12-BODY")).hasValueSatisfying(config -> {
            assertThat(config.active()).isFalse();
            assertThat(config.printAreas()).hasSize(1);
            assertThat(config.model3d().fileKey()).startsWith("print-models/");
        });

        createWithFile(cup("CUP12-BODY", "Thân ly", null))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_CODE_TAKEN"));
    }

    @Test
    void aTemplateIsNotCreatedWithoutItsFileOrWithAFileThatIsNotAGlb() throws Exception {
        mvc.perform(post(base).contentType(MediaType.APPLICATION_JSON).content(cup("CUP12-BODY", "Thân ly", null)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_MODEL_FILE_REQUIRED"));
        mvc.perform(multipart(base).file(TemplateModelFiles.templatePart(cup("CUP12-BODY", "Thân ly", null))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_MODEL_FILE_REQUIRED"));
        mvc.perform(multipart(base).file(TemplateModelFiles.templatePart(cup("CUP12-BODY", "Thân ly", null)))
                        .file(new MockMultipartFile("file", "model.glb", "application/octet-stream",
                                "PK this is a zip, not a glb".getBytes(java.nio.charset.StandardCharsets.UTF_8))))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.errorCode").value("UNSUPPORTED_MEDIA_TYPE"));

        assertThat(printConfigs.ofVariant(sku, "CUP12-BODY")).isEmpty();
    }

    @Test
    void aTemplateWithAFileMapsEveryAreaToItsPrintMesh() throws Exception {
        String unmapped = cup("CUP12-BODY", "Thân ly", null).replace("}]}", "}],\"model3d\":{\"surfaces\":[]}}");
        createWithFile(unmapped)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_SURFACES_INVALID"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("model3d.surfaces"))
                .andExpect(jsonPath("$.fieldErrors[0].code").value("PrintAreaMissing"));
        String misnamed = cup("CUP12-BODY", "Thân ly", null)
                .replace("}]}", "}],\"model3d\":{\"surfaces\":[{\"printAreaCode\":\"BODY\",\"meshName\":\"Cup_Body\"}]}}");
        createWithFile(misnamed)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("model3d.surfaces[0].meshName"))
                .andExpect(jsonPath("$.fieldErrors[0].code").value("MeshNameMismatch"));

        assertThat(printConfigs.ofVariant(sku, "CUP12-BODY")).isEmpty();
    }

    @Test
    void whatTheModelDoesNotHaveIsRefused() throws Exception {
        String bagWithThreeSides = "{\"code\":\"BAG-3\",\"name\":\"x\",\"allowedFileFormats\":[\"image/png\"],"
                + "\"maxFileSizeMb\":20,\"model\":{\"kind\":\"parametric-bag\",\"widthMm\":260,\"gussetMm\":120,"
                + "\"heightMm\":320,\"topFoldMm\":40,\"bottomMarginMm\":0,\"material\":\"kraft-brown\"},"
                + "\"printAreas\":[{\"code\":\"FRONT\",\"name\":\"a\"},"
                + "{\"code\":\"BACK\",\"name\":\"b\"},"
                + "{\"code\":\"LEFT\",\"name\":\"c\"}]}";
        createWithFile(bagWithThreeSides)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_INVALID"));
        createWithFile(cup("CUP12-BODY", "Thân ly", null).replace("parametric-cup", "gltf"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_INVALID"));
        createWithFile(cup("cup lower", "Thân ly", null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_INVALID"));
    }

    private static String bag(String code, String extraModel, Long version) {
        return "{" + (code == null ? "" : "\"code\":\"" + code + "\",") + "\"name\":\"Túi M\","
                + "\"allowedFileFormats\":[\"image/png\"],\"maxFileSizeMb\":20,\"model\":{\"kind\":\"parametric-bag\","
                + "\"widthMm\":260,\"gussetMm\":120,\"heightMm\":320,\"topFoldMm\":40," + extraModel
                + "\"bottomMarginMm\":0,\"material\":\"kraft-brown\"},"
                + "\"printAreas\":[{\"code\":\"FRONT\",\"name\":\"a\"},"
                + "{\"code\":\"BACK\",\"name\":\"b\"},"
                + "{\"code\":\"LEFT\",\"name\":\"c\"},"
                + "{\"code\":\"RIGHT\",\"name\":\"d\"}]"
                + (version == null ? "" : ",\"version\":" + version) + "}";
    }

    /**
     * A bag keeps no glue flap and no bottom fold (owner decision 2026-12-01): the printer lays out the flat sheet; and
     * no handle (2026-12-03): a handle is only a shape in the file. An older client still sending them is not refused;
     * they are not stored and do not come back.
     */
    @Test
    void aBagKeepsNoGlueFlapBottomFoldOrHandle() throws Exception {
        JsonNode created = data(createWithFile(bag("BAG-M",
                "\"glueFlapMm\":25,\"bottomFoldMm\":60,\"handle\":\"twisted\",", null))
                .andExpect(status().isCreated()));
        String id = created.get("templateId").asText();
        assertThat(created.get("model").has("glueFlapMm")).isFalse();
        assertThat(created.get("model").has("bottomFoldMm")).isFalse();
        assertThat(created.get("model").has("handle")).isFalse();
        assertThat(jdbc.queryForObject("SELECT jsonb_exists_any(model_params_json, "
                + "array['glueFlapMm', 'bottomFoldMm', 'handle']) FROM product.customization_templates WHERE id = ?::uuid",
                Boolean.class, id)).isFalse();
        // A face is the bag's height under the top fold, a side its gusset wide.
        assertThat(created.get("printAreas").get(0).get("widthMm").asDouble()).isEqualTo(260);
        assertThat(created.get("printAreas").get(0).get("heightMm").asDouble()).isEqualTo(280);
        assertThat(created.get("printAreas").get(2).get("widthMm").asDouble()).isEqualTo(120);
        assertThat(created.get("printAreas").get(0).has("bleedMm")).isFalse();
        assertThat(created.get("printAreas").get(0).has("safeMarginMm")).isFalse();
    }

    /** A paper box as the back office sends it (owner decision 2026-12-26): its outer sizes, its six faces by name. */
    private static String box(String code, Long version) {
        return "{" + (code == null ? "" : "\"code\":\"" + code + "\",") + "\"name\":\"Hộp bánh M\","
                + "\"allowedFileFormats\":[\"image/png\"],\"maxFileSizeMb\":20,\"model\":{\"kind\":\"parametric-box\","
                + "\"widthMm\":200,\"depthMm\":150,\"heightMm\":80,\"material\":\"kraft-white\"},"
                + "\"printAreas\":[{\"code\":\"TOP\",\"name\":\"Mặt nắp\"},{\"code\":\"FRONT\",\"name\":\"Mặt trước\"},"
                + "{\"code\":\"BACK\",\"name\":\"Mặt sau\"},{\"code\":\"LEFT\",\"name\":\"Mặt trái\"},"
                + "{\"code\":\"RIGHT\",\"name\":\"Mặt phải\"},{\"code\":\"BOTTOM\",\"name\":\"Mặt đáy\"}]"
                + (version == null ? "" : ",\"version\":" + version) + "}";
    }

    /** The model and the six faces, as both the back office and the storefront read them. */
    private static final String BOX_READ = """
            "model": {"kind": "parametric-box", "widthMm": 200.0, "depthMm": 150.0, "heightMm": 80.0,
                      "material": "kraft-white"},
            "printAreas": [
              {"code": "TOP", "name": "Mặt nắp", "xMm": 0.0, "yMm": 0.0, "widthMm": 200.0, "heightMm": 150.0,
               "shape": {"type": "rect"}, "uvMapping": {"meshPart": "top"}},
              {"code": "FRONT", "name": "Mặt trước", "widthMm": 200.0, "heightMm": 80.0,
               "shape": {"type": "rect"}, "uvMapping": {"meshPart": "front"}},
              {"code": "BACK", "name": "Mặt sau", "widthMm": 200.0, "heightMm": 80.0,
               "shape": {"type": "rect"}, "uvMapping": {"meshPart": "back"}},
              {"code": "LEFT", "name": "Mặt trái", "widthMm": 150.0, "heightMm": 80.0,
               "shape": {"type": "rect"}, "uvMapping": {"meshPart": "left"}},
              {"code": "RIGHT", "name": "Mặt phải", "widthMm": 150.0, "heightMm": 80.0,
               "shape": {"type": "rect"}, "uvMapping": {"meshPart": "right"}},
              {"code": "BOTTOM", "name": "Mặt đáy", "widthMm": 200.0, "heightMm": 150.0,
               "shape": {"type": "rect"}, "uvMapping": {"meshPart": "bottom"}}]""";

    private static List<String> codes(JsonNode areas) {
        List<String> codes = new java.util.ArrayList<>();
        areas.forEach(area -> codes.add(area.get("code").asText()));
        return codes;
    }

    /** The options as {@code METHOD LAYOUT}, in their order. */
    private static List<String> offered(JsonNode options) {
        List<String> offered = new java.util.ArrayList<>();
        options.forEach(o -> offered.add(o.get("methodCode").asText() + " " + o.get("printLayout").asText()));
        return offered;
    }

    private static final List<String> BOX_OFFERS = List.of("SCREEN ONE_SIDE", "OFFSET ONE_SIDE", "OFFSET FULL_WRAP",
            "FLEXO ONE_SIDE", "FLEXO FULL_WRAP");

    @Test
    void aBoxTemplateReachesTheStorefrontWithItsSixFacesAndItsPrintOptions() throws Exception {
        long boxes = boardTemplates("BOX");
        long bags = boardTemplates("BAG");
        JsonNode created = data(createWithFile(box("HOP-M", null)).andExpect(status().isCreated())
                .andExpect(content().json("{\"data\": {\"code\": \"HOP-M\", \"active\": false, " + BOX_READ + "}}")));
        assertThat(codes(created.get("printAreas")))
                .containsExactly("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM");
        assertThat(created.get("model").size()).as("nothing of a cup or a bag").isEqualTo(5);
        assertThat(created.get("model3d").get("surfaces").findValuesAsText("meshName")).containsExactlyInAnyOrder(
                "print:TOP", "print:FRONT", "print:BACK", "print:LEFT", "print:RIGHT", "print:BOTTOM");
        // The board of a box and the paper of a bag have one code and are counted apart.
        assertThat(boardTemplates("BOX")).isEqualTo(boxes + 1);
        assertThat(boardTemplates("BAG")).isEqualTo(bags);

        activate(created.get("templateId").asText(), created.get("version").asLong()).andExpect(status().isOk());
        String slug = publish(productId, sku);
        JsonNode template = data(mvc.perform(get("/api/v1/catalog/variants/" + slug + "/customization"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"data\": {\"templates\": [{\"code\": \"HOP-M\", "
                        + "\"material\": {\"code\": \"kraft-white\", \"name\": \"Bìa kraft trắng\", "
                        + "\"tone\": \"WHITE\"}, "
                        + BOX_READ + "}]}}"))).get("templates").get(0);
        assertThat(codes(template.get("printAreas")))
                .containsExactly("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM");
        assertThat(template.get("model").size()).isEqualTo(5);
        assertThat(offered(template.get("printOptions"))).containsExactlyInAnyOrderElementsOf(BOX_OFFERS);
        // A guest's page reads the same options, without the template or the rule behind them.
        JsonNode guest = data(mvc.perform(get("/api/v1/catalog/variants/" + slug + "/print-options"))
                .andExpect(status().isOk()));
        assertThat(offered(guest)).containsExactlyInAnyOrderElementsOf(BOX_OFFERS);
        assertThat(guest).allSatisfy(option -> {
            assertThat(option.get("maxColours").asInt()).isPositive();
            assertThat(option.has("templateId")).isFalse();
            assertThat(option.has("fingerprint")).isFalse();
        });
        assertThat(template.get("printOptions")).allSatisfy(option -> {
            assertThat(option.get("productTypeCode").asText()).isEqualTo("BOX_KRAFT_WHITE");
            assertThat(option.has("frameWidthMm")).isFalse();
            assertThat(option.has("seamMode")).isFalse();
        });
    }

    /** The print configurations counted on the board or paper {@code kraft-white} of {@code shape}. */
    private long boardTemplates(String shape) throws Exception {
        for (JsonNode material : data(mvc.perform(get("/api/v1/print-materials")).andExpect(status().isOk()))) {
            if (material.get("code").asText().equals("kraft-white") && material.get("shape").asText().equals(shape)) {
                return material.get("templateCount").asLong();
            }
        }
        throw new AssertionError("no kraft-white of shape " + shape);
    }

    @Test
    void aBoxWithoutAFaceASizeOrItsOwnBoardIsRefusedOnItsField() throws Exception {
        createWithFile(box("HOP-5", null).replace(",{\"code\":\"BOTTOM\",\"name\":\"Mặt đáy\"}", ""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_INVALID"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("printAreas"))
                .andExpect(jsonPath("$.fieldErrors[0].code").value("PrintAreaSet"));
        createWithFile(box("HOP-D", null).replace("\"depthMm\":150,", ""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("model.depthMm"));
        createWithFile(box("HOP-D", null).replace("\"depthMm\":150", "\"depthMm\":2500"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("model.depthMm"));
        // Brown kraft is a paper bags are made of; no box has it yet.
        createWithFile(box("HOP-N", null).replace("kraft-white", "kraft-brown"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_INVALID"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("model.material"))
                .andExpect(jsonPath("$.fieldErrors[0].message").value(
                        "Print material kraft-brown is for a BAG, not a BOX"));
        assertThat(printConfigs.ofVariant(sku, "HOP-N")).isEmpty();
    }

    /**
     * The boxes sold before 2026-12-26 were entered as bags with no fold, four sides of them printed. The same template
     * becomes a box only with a new file; its four walls keep their codes and the lid and base are added.
     */
    @Test
    void aFourSidedTemplateBecomesABoxOnlyWithItsNewFile() throws Exception {
        String fourSided = bag("HOP-CU", "", null).replace("\"widthMm\":260,\"gussetMm\":120,\"heightMm\":320,"
                + "\"topFoldMm\":40", "\"widthMm\":200,\"gussetMm\":150,\"heightMm\":80,\"topFoldMm\":0")
                .replace("kraft-brown", "kraft-white");
        JsonNode created = data(createWithFile(fourSided).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.printAreas.length()").value(4)));
        String id = created.get("templateId").asText();
        long version = created.get("version").asLong();
        assertThat(offered(json.valueToTree(printMethods.optionsOf(UUID.fromString(id)))))
                .contains("OFFSET TWO_SIDES");

        updateJson(id, box(null, version)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_MODEL_FILE_REQUIRED"));
        JsonNode box = data(mvc.perform(TemplateModelFiles.updateWithFile(base + "/" + id, box(null, version)))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"data\": {\"code\": \"HOP-CU\", " + BOX_READ + "}}")));
        assertThat(codes(box.get("printAreas"))).containsExactly("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM");
        assertThat(offered(json.valueToTree(printMethods.optionsOf(UUID.fromString(id)))))
                .containsExactlyInAnyOrderElementsOf(BOX_OFFERS);
    }

    /** FE request BE-18: a template narrows the studio's fonts only to fonts the studio offers. */
    @Test
    void aTemplateAllowsOnlyFontsTheStudioOffers() throws Exception {
        String withFonts = cup("CUP12-BODY", "Thân ly", null).replace("\"maxFileSizeMb\":20,",
                "\"maxFileSizeMb\":20,\"allowedFontCodes\":[\"montserrat\",\"comic-sans\"],");
        mvc.perform(TemplateModelFiles.create(base, withFonts).header("Accept-Language", "vi"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("allowedFontCodes"))
                .andExpect(jsonPath("$.fieldErrors[0].message").value(
                        "Phông chữ comic-sans không có trong danh sách phông của công cụ thiết kế: hãy chọn trong "
                                + "danh sách."));
        createWithFile(withFonts.replace(",\"comic-sans\"", ",\"pacifico\""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.allowedFontCodes[1]").value("pacifico"));
        // No list is every font, as before.
        createWithFile(cup("CUP12-ALL", "Thân ly", null)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.allowedFontCodes").doesNotExist());
    }

    /** BE-12: a refusal names the request field it is about, by the path the back office's form maps. */
    @Test
    void anInvalidTemplateNamesTheFieldAtFault() throws Exception {
        createWithFile(cup("CUP12-BODY", "Thân ly", null)
                .replace("\"bandTopOffsetMm\":6", "\"bandTopOffsetMm\":-1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_INVALID"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("model.bandTopOffsetMm"))
                .andExpect(jsonPath("$.fieldErrors[0].message").value(
                        "The band top offset must be 0 or more and at most 2000 mm"));
        createWithFile(cup("CUP12-BODY", "Thân ly", null).replace("\"heightMm\":110", "\"heightMm\":3000"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("model.heightMm"));
        createWithFile(cup("CUP12-BODY", "Thân ly", null).replace("parametric-cup", "gltf"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("model.kind"));
    }

    @Test
    void anUpdateRecomputesTheAreasAndAStaleOneIsRefused() throws Exception {
        JsonNode created = data(createWithFile(cup("CUP12-BODY", "Thân ly", null)).andExpect(status().isCreated()));
        String id = created.get("templateId").asText();
        long version = created.get("version").asLong();

        updateJson(id, cup(null, "Thân ly in", version + 5))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
        JsonNode updated = data(updateJson(id, cup(null, "Thân ly in", version)).andExpect(status().isOk()));

        assertThat(updated.get("code").asText()).isEqualTo("CUP12-BODY");
        assertThat(updated.get("printAreas")).hasSize(1);
        assertThat(updated.get("printAreas").get(0).get("name").asText()).isEqualTo("Thân ly in");
        assertThat(updated.get("printAreas").get(0).get("widthMm").asDouble())
                .isEqualTo(created.get("printAreas").get(0).get("widthMm").asDouble());
        assertThat(updated.get("model3d").get("surfaces")).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product.print_areas WHERE template_id = ?::uuid",
                Long.class, id)).isEqualTo(1);
        assertThat(updated.get("version").asLong()).isGreaterThan(version);
    }

    /**
     * Review of 2F-2: names live in the print area rows, so an edit of only those used to leave the
     * template's version where it was - and a second editor holding that version overwrote it.
     */
    @Test
    void anEditOfOnlyTheAreaNamesMovesTheVersionSoAStaleEditorIsRefused() throws Exception {
        JsonNode created = data(createWithFile(cup("CUP12-BODY", "Thân ly", null)).andExpect(status().isCreated()));
        String id = created.get("templateId").asText();
        long read = created.get("version").asLong();

        JsonNode first = data(updateJson(id, cup(null, "Thân", read)).andExpect(status().isOk()));

        assertThat(first.get("version").asLong()).isGreaterThan(read);
        assertThat(first.get("printAreas").get(0).get("name").asText()).isEqualTo("Thân");
        updateJson(id, cup(null, "Thân ly", read))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("OPTIMISTIC_LOCK"));
    }

    /**
     * The measurements are generated from the {@code .glb}: without a new file they, the model's kind and the mesh map
     * stay as they are, while the Sales Manager's own values change freely; with a file everything changes together.
     */
    @Test
    void whatTheFileDeterminesChangesOnlyWithANewFile() throws Exception {
        JsonNode created = data(createWithFile(cup("CUP12-BODY", "Thân ly", null)).andExpect(status().isCreated()));
        String id = created.get("templateId").asText();
        long version = created.get("version").asLong();

        updateJson(id, cup(null, "Thân ly", version).replace("\"topDiameterMm\":90", "\"topDiameterMm\":95"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_MODEL_FILE_REQUIRED"));
        updateJson(id, TemplateModelFiles.withSurfaces(cup(null, "Thân ly", version)).replace("print:BODY", "print:BODY-2"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_MODEL_FILE_REQUIRED"));
        // The saved values sent back - surfaces included, a little off below the stored hundredth - are no change.
        JsonNode renamed = data(updateJson(id, TemplateModelFiles.withSurfaces(cup(null, "Thân ly", version))
                        .replace("\"heightMm\":110", "\"heightMm\":110.001")
                        .replace("\"rimMm\":3", "\"rimMm\":4").replace("Ly 12oz - thân ly", "Ly 12oz mới"))
                .andExpect(status().isOk()));
        assertThat(renamed.get("name").asText()).isEqualTo("Ly 12oz mới");
        assertThat(renamed.get("model").get("rimMm").asDouble()).isEqualTo(4);

        // A refused file save changes nothing: the version a client holds is still good.
        long held = renamed.get("version").asLong();
        mvc.perform(TemplateModelFiles.updateWithFile(base + "/" + id, cup(null, "Thân ly", held)
                        .replace("}]", "}],\"model3d\":{\"surfaces\":[{\"printAreaCode\":\"BODY\","
                                + "\"meshName\":\"Body\"}]}")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_SURFACES_INVALID"));

        JsonNode resized = data(mvc.perform(TemplateModelFiles.updateWithFile(base + "/" + id,
                        cup(null, "Thân ly", held).replace("\"topDiameterMm\":90", "\"topDiameterMm\":95")))
                .andExpect(status().isOk()));
        assertThat(resized.get("model").get("topDiameterMm").asDouble()).isEqualTo(95);
        assertThat(resized.get("printAreas").get(0).get("widthMm").asDouble())
                .isGreaterThan(created.get("printAreas").get(0).get("widthMm").asDouble());
        assertThat(resized.get("model3d").get("hasFile").asBoolean()).isTrue();
        assertThat(resized.get("version").asLong()).isGreaterThan(held);
    }

    @Test
    void theModelFileIsNoLongerReplacedOnItsOwn() throws Exception {
        JsonNode created = data(createWithFile(cup("CUP12-BODY", "Thân ly", null)).andExpect(status().isCreated()));
        String id = created.get("templateId").asText();

        int answered = mvc.perform(multipart(org.springframework.http.HttpMethod.PUT, base + "/" + id + "/model-file")
                        .file(TemplateModelFiles.glbPart())
                        .param("version", created.get("version").asText()))
                .andReturn().getResponse().getStatus();

        assertThat(answered).isIn(404, 405);
        assertThat(jdbc.queryForObject("SELECT model_file_key FROM product.customization_templates WHERE id = ?::uuid",
                String.class, id)).startsWith("print-models/");
    }

    @Test
    void activatingATemplateRetiresTheVariantsActiveOne() throws Exception {
        JsonNode first = data(createWithFile(cup("CUP12-A", "Thân ly", null)).andExpect(status().isCreated()));
        JsonNode second = data(createWithFile(cup("CUP12-B", "Thân ly", null)).andExpect(status().isCreated()));

        activate(first.get("templateId").asText(), first.get("version").asLong())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));
        activate(second.get("templateId").asText(), second.get("version").asLong())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));

        assertThat(printConfigs.ofVariant(sku, "CUP12-A")).hasValueSatisfying(c -> assertThat(c.active()).isFalse());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product.customization_templates WHERE variant_id = ? "
                + "AND is_active", Long.class, variantId)).isEqualTo(1);

        // A template can be retired whatever the product is doing.
        JsonNode active = data(mvc.perform(get(base + "/" + second.get("templateId").asText())));
        mvc.perform(post(base + "/" + second.get("templateId").asText() + "/deactivation")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"version\":" + active.get("version") + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));
    }

    /** Hikari runs with auto-commit off: a statement outside a transaction would never be seen by the request. */
    private void sql(String statement, Object... args) {
        tx.executeWithoutResult(status -> jdbc.update(statement, args));
    }

    /**
     * A template written before files were required has none, or a partial mesh map: it is still read and its free
     * values edited, but it is offered to customers only once it has its file and every area on its print mesh.
     */
    @Test
    void activationNeedsTheFileAndACompleteMeshMap() throws Exception {
        JsonNode created = data(createWithFile(cup("CUP12-LEGACY", "Thân ly", null)).andExpect(status().isCreated()));
        String id = created.get("templateId").asText();
        long version = created.get("version").asLong();
        sql("UPDATE product.customization_templates SET model_file_key = NULL, model_file_name = NULL, "
                + "model_file_checksum = NULL, model_surfaces_json = '[]'::jsonb WHERE id = ?::uuid", id);

        activate(id, version)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_MODEL_FILE_REQUIRED"));
        // No model at all either (written before models were stored): the same 409, the same fix (FE 2026-11-17 B-2).
        String noModel = data(createWithFile(cup("CUP12-NOMODEL", "Thân ly", null)).andExpect(status().isCreated()))
                .get("templateId").asText();
        sql("UPDATE product.customization_templates SET model_params_json = NULL, model_file_key = NULL, "
                + "model_file_name = NULL, model_file_checksum = NULL, model_surfaces_json = '[]'::jsonb "
                + "WHERE id = ?::uuid", noModel);
        activate(noModel, jdbc.queryForObject("SELECT version FROM product.customization_templates WHERE id = ?::uuid",
                Long.class, noModel))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_MODEL_FILE_REQUIRED"));
        mvc.perform(get(base + "/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.model3d.hasFile").value(false));
        JsonNode renamed = data(updateJson(id, cup(null, "Thân ly", version).replace("Ly 12oz - thân ly", "Ly cũ"))
                .andExpect(status().isOk()));
        updateJson(id, cup(null, "Thân ly", renamed.get("version").asLong()).replace("\"heightMm\":110", "\"heightMm\":112"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_MODEL_FILE_REQUIRED"));

        JsonNode withFile = data(mvc.perform(TemplateModelFiles.updateWithFile(base + "/" + id,
                cup(null, "Thân ly", renamed.get("version").asLong()))).andExpect(status().isOk()));
        sql("UPDATE product.customization_templates SET model_surfaces_json = '[]'::jsonb WHERE id = ?::uuid",
                id);
        activate(id, withFile.get("version").asLong())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_SURFACES_INVALID"))
                .andExpect(jsonPath("$.fieldErrors[0].code").value("PrintAreaMissing"));
        sql("UPDATE product.customization_templates SET model_surfaces_json = "
                + "'[{\"printAreaCode\":\"BODY\",\"meshName\":\"print:BODY\"}]'::jsonb WHERE id = ?::uuid", id);
        activate(id, withFile.get("version").asLong())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(true));
    }

    @Test
    void aReferenceDieLineIsAttachedAndLinked() throws Exception {
        JsonNode created = data(createWithFile(cup("CUP12-BODY", "Thân ly", null)).andExpect(status().isCreated()));
        String id = created.get("templateId").asText();
        var image = new BufferedImage(20, 10, BufferedImage.TYPE_INT_RGB);
        var png = new ByteArrayOutputStream();
        ImageIO.write(image, "png", png);
        mvc.perform(get(base + "/" + id + "/reference-file/download-url"))
                .andExpect(status().isNotFound());

        mvc.perform(multipart(base + "/" + id + "/reference-file")
                        .file(new MockMultipartFile("file", "khuon-ly.png", "image/png", png.toByteArray()))
                        .param("version", created.get("version").asText())
                        .with(request -> {
                            request.setMethod("PUT");
                            return request;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.referenceFileName").value("khuon-ly.png"));
        // The test profile stores files locally, which signs no browser links; the MinIO tests cover signing.
        assertThat(jdbc.queryForObject("SELECT reference_file_key FROM product.customization_templates WHERE id = "
                + "?::uuid", String.class, id)).startsWith("print-templates/");
    }

    @Test
    void theStorefrontReadsThePublishedProductsActiveTemplates() throws Exception {
        JsonNode created = data(createWithFile(cup("CUP12-BODY", "Thân ly", null)).andExpect(status().isCreated()));
        activate(created.get("templateId").asText(), created.get("version").asLong())
                .andExpect(status().isOk());
        String slug = publish(productId, sku);

        mvc.perform(get("/api/v1/catalog/variants/" + slug + "/customization"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.productId").value(productId.toString()))
                .andExpect(jsonPath("$.data.kind").value("CUSTOMIZABLE"))
                .andExpect(jsonPath("$.data.templates.length()").value(1))
                .andExpect(jsonPath("$.data.templates[0].sku").value(sku))
                .andExpect(jsonPath("$.data.templates[0].code").value("CUP12-BODY"))
                .andExpect(jsonPath("$.data.templates[0].printAreas[0].shape.type").value("annular-sector"));
        // The studio names a design by the variant page's own title (kltn-docs 13 chốt lại 2026-12-02).
        String title = data(mvc.perform(get("/api/v1/catalog/variants/" + slug)).andExpect(status().isOk()))
                .get("title").asText();
        assertThat(title).isNotBlank();
        mvc.perform(get("/api/v1/catalog/variants/" + slug + "/customization"))
                .andExpect(jsonPath("$.data.productTitle").value(title));

        mvc.perform(get("/api/v1/catalog/variants/no-such-product-" + UUID.randomUUID() + "/customization"))
                .andExpect(status().isNotFound());

    }

    /**
     * WF4 UX audit S08-2 (BE#479): a cup band stored the way the demo seeds write it, {@code {"type":
     * "annular-sector"}} with no numbers, is read as the cup model computes it: the storefront gets the same answer it
     * got before the numbers were taken out, not a 400.
     */
    @Test
    void aCupBandStoredWithNoNumbersStillOpensTheStudio() throws Exception {
        JsonNode created = data(createWithFile(cup("CUP12-BODY", "Thân ly", null)).andExpect(status().isCreated()));
        activate(created.get("templateId").asText(), created.get("version").asLong())
                .andExpect(status().isOk());
        String slug = publish(productId, sku);
        JsonNode complete = data(mvc.perform(get("/api/v1/catalog/variants/" + slug + "/customization"))
                .andExpect(status().isOk())).get("templates").get(0).get("printAreas").get(0).get("shape");
        assertThat(complete.get("innerRadiusMm").asDouble()).isPositive();

        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.print_areas SET shape_json = "
                + "'{\"type\": \"annular-sector\"}'::jsonb WHERE template_id = ?::uuid",
                created.get("templateId").asText()));

        JsonNode stripped = data(mvc.perform(get("/api/v1/catalog/variants/" + slug + "/customization"))
                .andExpect(status().isOk())).get("templates").get(0).get("printAreas").get(0).get("shape");
        assertThat(stripped).isEqualTo(complete);
    }

    /** Publishes a product straight in the source, as the catalogue search tests do, and returns the variant page's slug. */
    private String publish(UUID product, String variantSku) {
        tx.executeWithoutResult(s -> {
            // Marked for the storefront too (kltn-docs 13 BR-19): only a marked variant is shown.
            jdbc.update("UPDATE product.variants SET status = 'PUBLISHED', published_at = NOW(), published_by = 'qa'"
                    + " WHERE product_id = ?", product);
            jdbc.update("""
                    INSERT INTO product.media (id, variant_id, url, is_published, published_at, published_by, created_by)
                    SELECT ?, v.id, 'https://example.test/cup.jpg', TRUE, NOW(), md5('demo:user:approver')::uuid,
                           md5('demo:user:editor')::uuid::text
                    FROM product.variants v WHERE v.sku = ?""", UUID.randomUUID(), variantSku);
            jdbc.update("""
                    UPDATE product.products SET status = 'PUBLISHED', published_at = NOW()
                    WHERE id = ?""", product);
        });
        projection.project(product);
        return jdbc.queryForObject("SELECT slug FROM product.variants WHERE sku = ?", String.class, variantSku);
    }
}
