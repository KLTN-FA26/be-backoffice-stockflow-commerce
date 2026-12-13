package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.json.CanonicalJson;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.storage.UploadInspection;
import com.stockflow.design.internal.service.CustomerDesignService;
import com.stockflow.product.api.CreateProductCommand;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.TaxClass;
import com.stockflow.product.internal.service.ProductVariantService;
import com.stockflow.support.ApprovedPrint;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TemplateModelFiles;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A design a customer makes on their own, through HTTP (kltn-docs 12 §4.1, §4.2, §4.7): started on a variant's active
 * template with the studio's empty layout, its layout saved canonically under the design's version, renamed, deleted
 * while a draft and then gone for everyone, reached by its owner only, at most 50 drafts a customer, and revised from an
 * approved design with its layout and images.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@AutoConfigureMockMvc
class CustomerDesignIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired ProductService products;
    @Autowired ProductVariantService variants;
    @Autowired CustomerDesignService designs;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @MockitoBean UploadInspection inspection;
    @MockitoBean CurrentUserProvider users;

    private UUID staff;
    private UUID productId;
    private String sku;
    private String templatesBase;
    private String templateId;
    private UUID owner;
    private UUID customerId;
    /** The customer's project every design here is started in (BR-23.2). */
    private String project;

    @BeforeEach
    void customizableProductWithAnActiveTemplateAndACustomer() throws Exception {
        staff = tx.execute(s -> ReferenceRows.user(entityManager));
        as(staff);
        productId = publishedProduct(ProductKind.CUSTOMIZABLE);
        var variant = variants.list(productId, 0, 1).items().getFirst();
        sku = variant.sku();
        templatesBase = "/api/v1/products/" + productId + "/variants/" + variant.id() + "/customization-templates";
        JsonNode template = data(mvc.perform(TemplateModelFiles.create(templatesBase, cupTemplate("CUP12-BODY")))
                .andExpect(status().isCreated()));
        templateId = template.get("templateId").asText();
        mvc.perform(post(templatesBase + "/" + templateId + "/activation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + template.get("version") + "}")).andExpect(status().isOk());
        UUID[] account = customerAccount();
        owner = account[0];
        customerId = account[1];
        as(owner);
        project = data(mvc.perform(post("/api/v1/design-projects").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Quán A\"}")).andExpect(status().isCreated())).get("id").asText();
    }

    // ---- fixtures ----

    private void as(UUID user) {
        when(users.current()).thenReturn(Optional.of(new CurrentUser(user, "test-" + user, Set.of(), Set.of(),
                DataScope.ALL, Set.of())));
    }

    /** An identity user and the ACTIVE customer whose own login it is: {user, customer}. */
    private UUID[] customerAccount() {
        return tx.execute(s -> {
            UUID user = ReferenceRows.user(entityManager);
            UUID customer = ReferenceRows.customer(entityManager);
            jdbc.update("UPDATE customer.customer SET user_id = ? WHERE id = ?", user, customer);
            return new UUID[] {user, customer};
        });
    }

    private UUID publishedProduct(ProductKind kind) {
        String code = "CDS-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        UUID id = products.create(new CreateProductCommand(code, "Ly giấy 12oz", null, "Ly",
                null, TaxClass.STANDARD, List.of())).productId();
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE product.products SET status = 'PUBLISHED', published_at = NOW() WHERE id = ?", id);
            // Marked for the storefront: a design starts only on such a variant (kltn-docs 12 BR-02, 13 BR-19).
            jdbc.update("UPDATE product.variants SET status = 'PUBLISHED', published_at = NOW(), published_by = 'qa' "
                    + "WHERE product_id = ?", id);
        });
        return id;
    }

    private static String cupTemplate(String code) {
        return "{\"code\":\"" + code + "\",\"name\":\"Ly 12oz - thân ly\",\"allowedFileFormats\":[\"image/png\"],"
                + "\"maxFileSizeMb\":20,\"model\":{\"kind\":\"parametric-cup\",\"topDiameterMm\":90,"
                + "\"bottomDiameterMm\":60,\"heightMm\":110,\"rimMm\":3,\"bandTopOffsetMm\":6,"
                + "\"bandBottomOffsetMm\":8,\"material\":\"paper-white\"},"
                + "\"printAreas\":[{\"code\":\"BODY\",\"name\":\"Thân ly\"}]}";
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    private ResultActions start(String name) throws Exception {
        return mvc.perform(post("/api/v1/designs/mine").contentType(MediaType.APPLICATION_JSON)
                .content("{\"productId\":\"" + productId + "\",\"sku\":\"" + sku
                        + "\",\"templateCode\":\"CUP12-BODY\",\"name\":\"" + name + "\",\"projectId\":\"" + project
                        + "\"}"));
    }

    private JsonNode started() throws Exception {
        return data(start("Ly quán A").andExpect(status().isCreated()));
    }

    private ResultActions save(String id, long version, String document) throws Exception {
        return mvc.perform(put("/api/v1/designs/" + id + "/document").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + ",\"document\":" + document + "}"));
    }

    /** The print block of {@link #layout}: screen printing on one side, one black ink. */
    private static final String PRINT = "\"print\":{\"methodCode\":\"SCREEN\",\"layout\":\"ONE_SIDE\","
            + "\"underbase\":false,\"inks\":[{\"hex\":\"#1A1A1A\",\"name\":\"Đen\"}]}, ";

    /** A layout of this design's template with {@code elements} on the cup's wall. */
    private String layout(String elements) {
        return "{\"schemaVersion\": 2, \"templateCode\": \"CUP12-BODY\", \"sku\": \"" + sku + "\", "
                + PRINT + "\"surfaces\": "
                + "{\"BODY\": {\"background\": {\"kind\": \"none\"}, \"elements\": [" + elements + "]}}}";
    }

    private static String text(String id) {
        return "{\"id\":\"" + id + "\",\"type\":\"text\",\"content\":\"Cà phê A\",\"color\":\"#1A1A1A\",\"sizePt\":12.50,"
                + "\"placement\":{\"u\":1e2,\"v\":-0.0,\"rotationDeg\":0,\"scale\":1}}";
    }

    private static String image(String id, String assetId) {
        return "{\"id\":\"" + id + "\",\"type\":\"image\",\"inks\":[],\"tone\":\"flat\",\"assetId\":\"" + assetId + "\",\"naturalWidthPx\":1000,"
                + "\"naturalHeightPx\":800,\"widthMm\":50,\"heightMm\":40}";
    }

    private UUID uploadedImage(String draftId) {
        UUID asset = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO design.design_asset (draft_id, id, storage_key, "
                + "original_name, content_type, size_bytes, checksum, width_px, height_px, created_at) VALUES "
                + "(?::uuid, ?, 'design-assets/2026/11/' || ? || '.png', 'logo.png', 'image/png', 2048, ?, 1000, 800, "
                + "NOW())", draftId, asset, asset.toString(), "b".repeat(64)));
        return asset;
    }

    private String storedLayout(String id) {
        return jdbc.queryForObject("SELECT document FROM design.design_document WHERE draft_id = ?::uuid",
                String.class, id);
    }

    // ---- tests ----

    @Test
    void aCustomerStartsADraftOnTheTemplateWithTheStudiosEmptyLayout() throws Exception {
        JsonNode draft = data(start("  Ly quán A  ").andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.sku").value(sku))
                .andExpect(jsonPath("$.data.templateCode").value("CUP12-BODY"))
                .andExpect(jsonPath("$.data.customerId").value(customerId.toString()))
                .andExpect(jsonPath("$.data.ownerUserId").value(owner.toString()))
                .andExpect(jsonPath("$.data.name").value("Ly quán A"))
                .andExpect(jsonPath("$.data.version").value(0))
                .andExpect(jsonPath("$.data.updatedAt").exists()));
        // The studio links back to the variant's storefront page (kltn-docs 13 chốt lại 2026-12-02).
        assertThat(draft.get("variantSlug").asText()).isEqualTo(jdbc.queryForObject(
                "SELECT slug FROM product.variants WHERE sku = ?", String.class, sku));
        String id = draft.get("id").asText();
        assertThat(draft.has("productSlug")).isFalse();
        assertThat(draft.has("reviewerUserId")).isFalse();

        JsonNode document = data(mvc.perform(get("/api/v1/designs/" + id + "/document"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(0))
                .andExpect(jsonPath("$.data.document.schemaVersion").value(1))
                .andExpect(jsonPath("$.data.document.surfaces.BODY.background.kind").value("none"))
                .andExpect(jsonPath("$.data.document.surfaces.BODY.elements.length()").value(0)));
        String stored = storedLayout(id);
        assertThat(CanonicalJson.canonicalize(stored)).isEqualTo(stored);
        assertThat(document.get("checksum").asText()).isEqualTo(CanonicalJson.sha256Hex(stored));
        assertThat(CanonicalJson.canonicalize(document.get("document").toString())).isEqualTo(stored);

        mvc.perform(get("/api/v1/designs/" + id + "/history"))
                .andExpect(jsonPath("$.data.items[0].decision").value("CREATED"));
        mvc.perform(get("/api/v1/designs").param("status", "DRAFT"))
                .andExpect(jsonPath("$.data.items[0].id").value(id));
    }

    private List<String> printColumns(String id) {
        return jdbc.queryForObject("SELECT print_method_code, print_layout FROM design.design_draft WHERE id = ?::uuid",
                (rs, n) -> java.util.Arrays.asList(rs.getString(1), rs.getString(2)), id);
    }

    private ResultActions startWith(String printJson) throws Exception {
        return mvc.perform(post("/api/v1/designs/mine").contentType(MediaType.APPLICATION_JSON)
                .content("{\"productId\":\"" + productId + "\",\"sku\":\"" + sku
                        + "\",\"templateCode\":\"CUP12-BODY\",\"name\":\"Ly in lụa\",\"projectId\":\"" + project
                        + "\"," + printJson + "}"));
    }

    @Test
    void aDesignStartedWithAPrintMethodIsALayoutOfVersionTwoAndItsDraftCarriesTheChoice() throws Exception {
        String id = data(startWith("\"printMethodCode\":\"SCREEN\",\"printLayout\":\"ONE_SIDE\"")
                .andExpect(status().isCreated())).get("id").asText();

        mvc.perform(get("/api/v1/designs/" + id + "/document"))
                .andExpect(jsonPath("$.data.document.schemaVersion").value(2))
                .andExpect(jsonPath("$.data.document.print.methodCode").value("SCREEN"))
                .andExpect(jsonPath("$.data.document.print.layout").value("ONE_SIDE"))
                .andExpect(jsonPath("$.data.document.print.underbase").value(false))
                .andExpect(jsonPath("$.data.document.print.inks.length()").value(0));
        assertThat(printColumns(id)).containsExactly("SCREEN", "ONE_SIDE");
        // Without one it is version 1 and the draft has none.
        assertThat(printColumns(started().get("id").asText())).containsExactly(null, null);

        // Both or neither, and one the template offers: dry offset prints plastic cups, not paper.
        long designs = jdbc.queryForObject("SELECT count(*) FROM design.design_draft", Long.class);
        startWith("\"printMethodCode\":\"SCREEN\"").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("printMethodCode"));
        startWith("\"printMethodCode\":\"DRY_OFFSET\",\"printLayout\":\"TWO_SIDES\"")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("printMethodCode"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_draft", Long.class)).isEqualTo(designs);
    }

    @Test
    void aLayoutIsStoredCanonicallyAndEverySaveMovesTheVersion() throws Exception {
        String id = started().get("id").asText();
        String sent = layout(text("t1"));

        JsonNode saved = data(save(id, 0, sent).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.document.surfaces.BODY.elements[0].placement.u").value(100)));
        String stored = storedLayout(id);
        assertThat(stored).isEqualTo(CanonicalJson.canonicalize(sent))
                .contains("\"sizePt\":12.5").contains("\"u\":100").contains("\"v\":0");
        assertThat(saved.get("checksum").asText()).isEqualTo(CanonicalJson.sha256Hex(stored));

        // A second tab still holding version 0 is refused, not allowed to overwrite.
        save(id, 0, layout("")).andExpect(status().isConflict());
        assertThat(storedLayout(id)).isEqualTo(stored);
        mvc.perform(get("/api/v1/designs/" + id)).andExpect(jsonPath("$.data.version").value(1));

        save(id, 1, layout("")).andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(2));
        mvc.perform(get("/api/v1/designs/" + id + "/document")).andExpect(jsonPath("$.data.version").value(2));
    }

    @Test
    void aLayoutThatIsNotThisDesignsIsRefused() throws Exception {
        String id = started().get("id").asText();

        save(id, 0, layout("").replace(PRINT, ""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("document"));
        save(id, 0, layout("").replace("CUP12-BODY", "CUP12-OTHER")).andExpect(status().isBadRequest());
        save(id, 0, layout("").replace("\"BODY\"", "\"FRONT\"")).andExpect(status().isBadRequest());
        save(id, 0, layout(text("t1") + "," + text("t1"))).andExpect(status().isBadRequest());
        save(id, 0, layout("{\"id\":\"x\",\"type\":\"video\"}")).andExpect(status().isBadRequest());
        // A print method that does not exist is the layout's fault (400 on document), not a key conflict (409).
        save(id, 0, layout("").replace("\"methodCode\":\"SCREEN\"", "\"methodCode\":\"ZZZ\""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("document"));
        List<String> many = new ArrayList<>();
        for (int i = 0; i <= 200; i++) {
            many.add(text("t" + i));
        }
        save(id, 0, layout(String.join(",", many))).andExpect(status().isBadRequest());
        // An image is one uploaded into this design, or none.
        save(id, 0, layout(image("i1", UUID.randomUUID().toString()))).andExpect(status().isBadRequest());
        String otherDesign = started().get("id").asText();
        UUID theirs = uploadedImage(otherDesign);
        save(id, 0, layout(image("i1", theirs.toString()))).andExpect(status().isBadRequest());
        UUID mine = uploadedImage(id);
        save(id, 0, layout(image("i1", mine.toString()))).andExpect(status().isOk());

        // The body is read as sent: a member given twice is refused, not silently taken once.
        mvc.perform(put("/api/v1/designs/" + id + "/document").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"version\":1,\"document\":" + layout("") + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("MALFORMED_REQUEST"));
        mvc.perform(put("/api/v1/designs/" + id + "/document").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"document\":" + layout("") + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("version"));
        assertThat(jdbc.queryForObject("SELECT version FROM design.design_draft WHERE id = ?::uuid", Long.class, id))
                .isEqualTo(1);
    }

    @Test
    void aLayoutOverTheLimitIsRefusedEvenWhenOnlyItsCanonicalFormIs() throws Exception {
        String id = started().get("id").asText();
        // Over the request cap: refused before anything reads it.
        save(id, 0, layout("{\"id\":\"t\",\"type\":\"text\",\"color\":\"#1A1A1A\",\"content\":\"" + "x".repeat(1_100_000) + "\"}"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.errorCode").value("REQUEST_BODY_TOO_LARGE"));
        // Under the cap, over the document limit.
        String padding = "\"" + "x".repeat(1_000_000) + "\"";
        save(id, 0, layout("{\"id\":\"t\",\"type\":\"text\",\"color\":\"#1A1A1A\",\"content\":" + padding + "}"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.errorCode").value("REQUEST_BODY_TOO_LARGE"));

        // 1e20 is four characters as sent and twenty-one once canonical: 300 kB in, 1.3 MB to store.
        List<String> numbers = new ArrayList<>();
        for (int i = 0; i < 60_000; i++) {
            numbers.add("1e20");
        }
        String strokes = "{\"id\":\"d\",\"type\":\"drawing\",\"strokes\":[" + String.join(",", numbers) + "]}";
        save(id, 0, layout(strokes))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.errorCode").value("REQUEST_BODY_TOO_LARGE"));
        assertThat(jdbc.queryForObject("SELECT version FROM design.design_draft WHERE id = ?::uuid", Long.class, id))
                .isZero();
    }

    @Test
    void aDraftIsRenamedAndDeletedAndThenGoneForEveryone() throws Exception {
        String id = started().get("id").asText();

        mvc.perform(put("/api/v1/designs/" + id + "/name").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0,\"name\":\"Ly chi nhánh 2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("Ly chi nhánh 2"))
                .andExpect(jsonPath("$.data.version").value(1));
        mvc.perform(put("/api/v1/designs/" + id + "/name").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0,\"name\":\"Cũ\"}")).andExpect(status().isConflict());
        mvc.perform(put("/api/v1/designs/" + id + "/name").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"name\":\" \"}")).andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/designs/" + id + "/archive").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ARCHIVED"));

        mvc.perform(get("/api/v1/designs/" + id)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/designs/" + id + "/document")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/designs/" + id + "/history")).andExpect(status().isNotFound());
        save(id, 2, layout("")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/designs")).andExpect(jsonPath("$.data.totalElements").value(0));
        mvc.perform(get("/api/v1/designs").param("status", "ARCHIVED"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("UNSUPPORTED_PARAMETER"));
        mvc.perform(get("/api/v1/designs").param("status", "SUBMITTED")).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT archived_at IS NOT NULL FROM design.design_draft WHERE id = ?::uuid",
                Boolean.class, id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_decision WHERE draft_id = ?::uuid AND "
                + "decision = 'ARCHIVED'", Long.class, id)).isEqualTo(1);
    }

    @Test
    void onlyItsOwnerReachesADesign() throws Exception {
        String id = started().get("id").asText();
        as(customerAccount()[0]);

        mvc.perform(get("/api/v1/designs/" + id)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/designs/" + id + "/document")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/designs/" + id + "/template")).andExpect(status().isNotFound());
        save(id, 0, layout("")).andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/designs/" + id + "/name").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0,\"name\":\"x\"}")).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/designs/" + id + "/archive").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0}")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/designs")).andExpect(jsonPath("$.data.totalElements").value(0));

        // Staff do not start a customer's design (BR-01): there is no customer to own it.
        as(staff);
        start("Nhân viên tạo").andExpect(status().isForbidden());
    }

    @Test
    void aDesignThatIsNoLongerADraftDoesNotChange() throws Exception {
        String id = started().get("id").asText();
        // Submitted from another tab: the status and the version both moved. The tab still holding version 0 is told
        // the design is no longer a draft (FE request 2026-11-18 BE-15), not that it is stale - as a submission is.
        tx.executeWithoutResult(s -> {
            ApprovedPrint.submitted(jdbc, id,
                    "status = 'PENDING_REVIEW', review_requested_at = NOW(), version = version + 1");
        });

        save(id, 0, layout("")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_DRAFT"));
        mvc.perform(put("/api/v1/designs/" + id + "/name").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0,\"name\":\"x\"}")).andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_DRAFT"));
        mvc.perform(post("/api/v1/designs/" + id + "/archive").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0}")).andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_DRAFT"));
        mvc.perform(get("/api/v1/designs/" + id + "/document")).andExpect(status().isOk());
    }

    @Test
    void aCustomerHoldsAtMostFiftyDrafts() throws Exception {
        String one = started().get("id").asText();
        tx.executeWithoutResult(s -> {
            for (int i = 0; i < 49; i++) {
                jdbc.update("INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, "
                        + "current_artifacts, owner_user_id, project_id) "
                        + "VALUES (?, ?, ?, 'DRAFT', NOW(), '{}'::jsonb, ?, ?)",
                        Identifiers.newId(), customerId, productId, owner,
                        ReferenceRows.designProject(jdbc, customerId));
            }
        });
        start("Bản thứ 51").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_DRAFT_LIMIT_REACHED"));

        mvc.perform(post("/api/v1/designs/" + one + "/archive").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0}")).andExpect(status().isOk());
        start("Bản thứ 50").andExpect(status().isCreated());
    }

    /** Two tabs starting the fiftieth draft at once: the per-customer lock lets exactly one through. */
    @Test
    void twoDraftsStartedAtOnceCannotBothTakeTheLastPlace() throws Exception {
        tx.executeWithoutResult(s -> {
            for (int i = 0; i < 49; i++) {
                jdbc.update("INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, "
                        + "current_artifacts, owner_user_id, project_id) "
                        + "VALUES (?, ?, ?, 'DRAFT', NOW(), '{}'::jsonb, ?, ?)",
                        Identifiers.newId(), customerId, productId, owner,
                        ReferenceRows.designProject(jdbc, customerId));
            }
        });
        var command = new CustomerDesignService.StartDesign(productId, sku, "CUP12-BODY", "Cùng lúc",
                UUID.fromString(project));
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<ErrorCode>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    try {
                        designs.start(owner, command);
                        return null;
                    } catch (BusinessException ex) {
                        return ex.errorCode();
                    }
                }));
            }
            go.countDown();
            List<ErrorCode> outcomes = new ArrayList<>();
            for (Future<ErrorCode> result : results) {
                outcomes.add(result.get(30, TimeUnit.SECONDS));
            }
            assertThat(outcomes).containsExactlyInAnyOrder(null, ErrorCode.DESIGN_DRAFT_LIMIT_REACHED);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM design.design_draft WHERE customer_id = ? AND "
                + "status = 'DRAFT'", Long.class, customerId)).isEqualTo(50);
    }

    @Test
    void whatCannotBeDesignedOnIsRefused() throws Exception {
        mvc.perform(post("/api/v1/designs/mine").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productId\":\"" + productId + "\",\"sku\":\"" + sku
                                + "\",\"templateCode\":\"NO-SUCH\",\"name\":\"x\",\"projectId\":\"" + project + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_NOT_FOUND"));
        mvc.perform(post("/api/v1/designs/mine").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productId\":\"" + productId + "\",\"sku\":\"" + sku + "\",\"name\":\"x\","
                                + "\"projectId\":\"" + project + "\"}"))
                .andExpect(status().isBadRequest());

        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'OWN', published_at = NULL, published_by = NULL WHERE sku = ?", sku));
        start("x").andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_NOT_FOUND"));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE product.variants SET status = 'PUBLISHED', unpublished_cause = NULL, published_at = NOW(), published_by = 'qa' WHERE sku = ?", sku));

        // Taken off the storefront: no new design starts on it, whatever button a page still shows (12 BR-02, Q10).
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'OWN', published_at = NULL, "
                        + "published_by = NULL WHERE sku = ?", sku));
        start("x").andExpect(status().isNotFound()).andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_NOT_FOUND"));
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE product.variants SET status = 'PUBLISHED', unpublished_cause = NULL, published_at = NOW(), "
                        + "published_by = 'qa' WHERE sku = ?", sku));

        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET status = 'BLOCKED' WHERE id = ?",
                customerId));
        start("x").andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_ACTIVE"));
    }

    /** B39: a draft keeps its template as it is now, even once customers can no longer start designs on it. */
    @Test
    void aDraftKeepsItsTemplateWhenTheTemplateIsDeactivated() throws Exception {
        String id = started().get("id").asText();
        mvc.perform(get("/api/v1/designs/" + id + "/template"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("CUP12-BODY"))
                .andExpect(jsonPath("$.data.active").value(true))
                .andExpect(jsonPath("$.data.printAreas[0].code").value("BODY"))
                .andExpect(jsonPath("$.data.printAreas[0].shape.type").value("annular-sector"));

        as(staff);
        long version = jdbc.queryForObject("SELECT version FROM product.customization_templates WHERE id = ?::uuid",
                Long.class, templateId);
        mvc.perform(post(templatesBase + "/" + templateId + "/deactivation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + "}")).andExpect(status().isOk());
        as(owner);

        // BE-11: no longer offered for new designs, still one this draft is submitted on (its variant is unchanged) -
        // which the catalogue, listing only active templates, cannot tell the studio. This fixture has no carton.
        mvc.perform(get("/api/v1/designs/" + id + "/template")).andExpect(jsonPath("$.data.active").value(false))
                .andExpect(jsonPath("$.data.designable").value(true))
                .andExpect(jsonPath("$.data.hasCartonSpec").value(false));
        save(id, 0, layout(text("t1"))).andExpect(status().isOk());
        start("Bản mới").andExpect(status().isNotFound());
    }

    @Test
    void aRevisionOfAnApprovedDesignCopiesItsLayoutAndImages() throws Exception {
        String id = started().get("id").asText();
        UUID logo = uploadedImage(id);
        save(id, 0, layout(image("i1", logo.toString()) + "," + text("t1"))).andExpect(status().isOk());
        UUID snapshot = Identifiers.newId();
        UUID preview = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            ApprovedPrint.submitted(jdbc, id, "status = 'APPROVED'");
            jdbc.update("INSERT INTO design.design_artifact (id, draft_id, storage_key, original_name, content_type, "
                    + "size_bytes, stored_at, checksum, created_at, artifact_role) VALUES (?, ?::uuid, "
                    + "'design-artifacts/2026/11/' || ? || '.png', 'preview.png', 'image/png', 10, NOW(), ?, NOW(), "
                    + "'CUSTOMER_PREVIEW')", preview, id, preview.toString(), "c".repeat(64));
            jdbc.update("INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, "
                    + "created_at, artifact_manifest, artifact_id, confirmed_by, reviewed_by, spec" + ApprovedPrint.COLUMNS
                    + ") VALUES (?, ?::uuid, ?, 'https://example.com/print.pdf', NOW(), NOW(), '[]'::jsonb, ?, ?, ?, "
                    + "'Logo'" + ApprovedPrint.VALUES + ")", snapshot, id,
                    "a".repeat(64), preview, staff, staff);
        });

        JsonNode revision = data(mvc.perform(post("/api/v1/designs/" + id + "/revisions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.parentSnapshotId").value(snapshot.toString()))
                .andExpect(jsonPath("$.data.sku").value(sku))
                .andExpect(jsonPath("$.data.templateCode").value("CUP12-BODY")));
        String copy = revision.get("id").asText();

        assertThat(storedLayout(copy)).isEqualTo(storedLayout(id));
        // The print choice comes with the layout (design-3d-print plan §4.4): derived from it, as on every write.
        assertThat(printColumns(copy)).containsExactly("SCREEN", "ONE_SIDE");
        assertThat(jdbc.queryForObject("SELECT storage_key FROM design.design_asset WHERE draft_id = ?::uuid AND id = ?",
                String.class, copy, logo)).startsWith("design-assets/");
        // It is a revision of the approved design, and it is in the source's project (BR-23.3).
        mvc.perform(get("/api/v1/designs/" + copy + "/history"))
                .andExpect(jsonPath("$.data.items[?(@.decision == 'DERIVED_FROM_SNAPSHOT')]").exists())
                .andExpect(jsonPath("$.data.items[?(@.decision == 'ADDED_TO_PROJECT')]").exists());
        // The copy is a draft of its own: its layout saves, the approved one's does not move.
        save(copy, revision.get("version").asLong(), layout(image("i1", logo.toString()))).andExpect(status().isOk());
        assertThat(storedLayout(id)).contains("t1");

        // kltn-docs 12 BR-02 (owner 2026-12-04): while the product and its variants are UNPUBLISHED no new design starts,
        // but what was approved is still revised; submitting the revision is what waits for the product.
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE product.products SET status = 'UNPUBLISHED', unpublished_at = NOW(), "
                    + "unpublish_reason = 'QA' WHERE id = ?", productId);
            jdbc.update("UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'PRODUCT', "
                    + "published_at = NULL, published_by = NULL WHERE product_id = ? AND status = 'PUBLISHED'",
                    productId);
        });
        start("Bản mới khi ngừng xuất bản").andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/designs/" + id + "/revisions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DRAFT"));
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE product.products SET status = 'PUBLISHED', unpublished_at = NULL, "
                    + "unpublish_reason = NULL WHERE id = ?", productId);
            jdbc.update("UPDATE product.variants SET status = 'PUBLISHED', unpublished_cause = NULL, "
                    + "published_at = NOW(), published_by = 'qa' WHERE product_id = ? AND unpublished_cause = 'PRODUCT'",
                    productId);
        });

        // Once the template is retired, the approved layout has nothing to be drawn on: no revision.
        as(staff);
        long version = jdbc.queryForObject("SELECT version FROM product.customization_templates WHERE id = ?::uuid",
                Long.class, templateId);
        mvc.perform(post(templatesBase + "/" + templateId + "/deactivation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + "}")).andExpect(status().isOk());
        as(owner);
        mvc.perform(post("/api/v1/designs/" + id + "/revisions"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("PRINT_CONFIG_NOT_FOUND"));
    }

    /** Review of 2F-3: the request carries more than the document, so a document at the limit must still fit. */
    @Test
    void aDocumentAtTheLimitSavesThoughItsRequestIsLarger() throws Exception {
        String id = started().get("id").asText();
        String empty = CanonicalJson.canonicalize(layout("{\"id\":\"t\",\"type\":\"text\",\"color\":\"#1A1A1A\",\"content\":\"\"}"));
        int room = 1_000_000 - empty.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        String full = layout("{\"id\": \"t\", \"type\": \"text\", \"color\": \"#1A1A1A\", \"content\": \"" + "x".repeat(room) + "\"}");

        save(id, 0, full).andExpect(status().isOk());
        assertThat(storedLayout(id).getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(1_000_000);
    }

    /**
     * 2F-6: the staff workflow is gone - its endpoints no longer exist - and staff never reach a customer's draft.
     */
    @Test
    void theStaffWorkflowIsGone() throws Exception {
        String id = started().get("id").asText();
        String base = "/api/v1/designs/" + id;

        as(staff);
        mvc.perform(get(base)).andExpect(status().isNotFound());
        as(owner);
        String[][] removed = {
                {"PUT", base + "/assignment", "{\"version\":0,\"reviewerId\":\"" + staff + "\"}"},
                {"PUT", base + "/specification", "{\"version\":0,\"spec\":\"x\"}"},
                {"POST", base + "/confirmation-requests", "{\"version\":0}"},
                {"POST", base + "/confirmations", "{\"version\":0,\"artifactId\":\"" + UUID.randomUUID() + "\"}"},
                {"POST", base + "/change-requests", "{\"version\":0,\"reason\":\"x\"}"},
                {"POST", base + "/confirmation-withdrawals", "{\"version\":0,\"reason\":\"x\"}"},
                {"POST", base + "/technical-reviews", "{\"version\":0}"},
                {"POST", "/api/v1/designs", "{}"}};
        for (String[] step : removed) {
            var request = step[0].equals("PUT") ? put(step[1]) : post(step[1]);
            int answered = mvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(step[2]))
                    .andReturn().getResponse().getStatus();
            assertThat(answered).as(step[0] + " " + step[1]).isIn(404, 405);
        }
        mvc.perform(get(base)).andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.version").value(0));
    }

    @Test
    void theStatusFilterTakesAnyCaseAndABlankOneIsNone() throws Exception {
        String id = started().get("id").asText();

        mvc.perform(get("/api/v1/designs").param("status", "draft")).andExpect(jsonPath("$.data.items[0].id").value(id));
        mvc.perform(get("/api/v1/designs").param("status", "")).andExpect(jsonPath("$.data.totalElements").value(1));
        mvc.perform(get("/api/v1/designs").param("status", "approved")).andExpect(jsonPath("$.data.totalElements").value(0));
    }

    /** Review of 2F-3: a revision of a design staff started is one more draft of the customer's too (B37). */
    @Test
    void aRevisionOfADesignStaffStartedCountsAgainstTheLimit() throws Exception {
        UUID approved = Identifiers.newId();
        UUID preview = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            // In the customer's project, so the revision has a project to be written into (BR-23.3).
            jdbc.update("INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, "
                    + "current_artifacts, owner_user_id, project_id) VALUES (?, ?, ?, 'APPROVED', NOW(), '{}'::jsonb, "
                    + "?, ?::uuid)", approved, customerId, productId, owner, project);
            jdbc.update("INSERT INTO design.design_artifact (id, draft_id, storage_key, original_name, content_type, "
                    + "size_bytes, stored_at, checksum, created_at, artifact_role) VALUES (?, ?, "
                    + "'design-artifacts/2026/11/' || ? || '.png', 'preview.png', 'image/png', 10, NOW(), ?, NOW(), "
                    + "'CUSTOMER_PREVIEW')", preview, approved, preview.toString(), "c".repeat(64));
            jdbc.update("INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, "
                    + "created_at, artifact_manifest, artifact_id, confirmed_by, reviewed_by, spec" + ApprovedPrint.COLUMNS
                    + ") VALUES (?, ?, ?, 'https://example.com/print.pdf', NOW(), NOW(), '[]'::jsonb, ?, ?, ?, 'Logo'"
                    + ApprovedPrint.VALUES + ")", Identifiers.newId(),
                    approved, "a".repeat(64), preview, staff, staff);
            for (int i = 0; i < 50; i++) {
                jdbc.update("INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, "
                        + "current_artifacts, owner_user_id, project_id) "
                        + "VALUES (?, ?, ?, 'DRAFT', NOW(), '{}'::jsonb, ?, ?)",
                        Identifiers.newId(), customerId, productId, owner,
                        ReferenceRows.designProject(jdbc, customerId));
            }
        });

        mvc.perform(post("/api/v1/designs/" + approved + "/revisions"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_DRAFT_LIMIT_REACHED"));
    }
}
