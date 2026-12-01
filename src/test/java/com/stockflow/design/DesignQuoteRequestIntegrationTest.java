package com.stockflow.design;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.storage.UploadInspection;
import com.stockflow.contracts.DesignQuoteRequested;
import com.stockflow.contracts.DesignReviewed;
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
 * A customer asks the sales staff for a quote on their approved design, over HTTP (kltn-docs 12 §4.8; 16 §4.2 step 5;
 * BR-15; B40; plan D7): one open request per design, which asking again changes; the sales staff list the requests,
 * read a design one is open on, and close the ones they answered. A quote asked with a submission goes to the project's
 * request (BR-25.1) - a design is submitted only through its project since 2026-12-01 (BR-19) - and is covered by
 * {@code DesignProjectIntegrationTest}.
 */
@IntegrationTest
@Import({PostgresContainer.class, RecordedEvents.class})
@AutoConfigureMockMvc
class DesignQuoteRequestIntegrationTest {

    private static final Set<PermissionCode> REVIEWER = Set.of(PermissionCode.of("design-designs", Action.APPROVE),
            PermissionCode.of("design-designs", Action.READ));
    private static final Set<PermissionCode> SALES = Set.of(PermissionCode.of("design-quote-requests", Action.READ),
            PermissionCode.of("design-designs", Action.READ));

    @Autowired MockMvc mvc;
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

    private UUID owner;
    private UUID customerId;
    private UUID manager;
    private UUID sales;
    private String sku;
    private String design;
    private String project;
    private String logo;
    private PrintSurface surface;

    @BeforeEach
    void aDraftReadyToSubmit() throws Exception {
        manager = tx.execute(s -> ReferenceRows.user(entityManager));
        sales = tx.execute(s -> ReferenceRows.user(entityManager));
        as(manager, Set.of());
        String code = "QRQ-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        UUID productId = products.create(new CreateProductCommand(code, "Ly giấy 12oz", null, null,
                "Ly", null, TaxClass.STANDARD, List.of())).productId();
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE product.products SET status = 'APPROVED', submitted_by = ?, submitted_at = NOW(), "
                    + "approved_by = ?, approved_at = NOW() WHERE id = ?", ReferenceRows.user(entityManager),
                    ReferenceRows.user(entityManager), productId);
            jdbc.update("UPDATE product.variants SET status = 'ACTIVE' WHERE product_id = ?", productId);
        });
        var variant = variants.list(productId, 0, 1).items().getFirst();
        sku = variant.sku();
        String base = "/api/v1/products/" + productId + "/variants/" + variant.id() + "/customization-templates";
        JsonNode template = data(mvc.perform(TemplateModelFiles.create(base,
                "{\"code\":\"CUP12-BODY\",\"name\":\"Ly 12oz\",\"allowedFileFormats\":[\"image/png\"],"
                        + "\"maxFileSizeMb\":20,\"model\":{\"kind\":\"parametric-cup\",\"topDiameterMm\":90,"
                        + "\"bottomDiameterMm\":60,\"heightMm\":110,\"rimMm\":3,\"bandTopOffsetMm\":6,"
                        + "\"bandBottomOffsetMm\":8,\"material\":\"paper-white\"},\"printAreas\":[{\"code\":\"BODY\","
                        + "\"name\":\"Thân ly\"}]}")).andExpect(status().isCreated()));
        String templateId = template.get("templateId").asText();
        mvc.perform(post(base + "/" + templateId + "/activation").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + template.get("version") + "}")).andExpect(status().isOk());
        var config = printConfigs.byId(UUID.fromString(templateId)).orElseThrow();
        surface = PrintSurface.of(config.model(), config.printAreas().get(0));
        units.add(new Sku(sku), new UomConversionDraft("CARTON", 50, new BigDecimal("4.2"), new BigDecimal("60"),
                new BigDecimal("40"), new BigDecimal("35"), true));
        String taxCode = Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000_000L,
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
        as(owner, Set.of());
        // Every design is started in one of its customer's projects (BR-23.2).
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
        String checksum = saveLayout((surface.uFrom() + surface.uTo()) / 2);
        upload("CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8), checksum);
        upload("PRINT_READY", "print.pdf", "application/pdf", pdf(surface.flatWidth(), surface.flatHeight()),
                checksum);
        upload("TECHNICAL_SPEC", "spec.pdf", "application/pdf", pdf(210, 297), checksum);
    }

    private void as(UUID user, Set<PermissionCode> permissions) {
        when(users.current()).thenReturn(Optional.of(new CurrentUser(user, "test-" + user, Set.of(), permissions,
                DataScope.ALL, Set.of())));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).get("data");
    }

    private long version() {
        return jdbc.queryForObject("SELECT version FROM design.design_draft WHERE id = ?::uuid", Long.class, design);
    }

    /** The logo placed at {@code u} across the wall; the layout's checksum. */
    private String saveLayout(double u) throws Exception {
        double v = (surface.vFrom() + surface.vTo()) / 2;
        String layout = "{\"schemaVersion\":1,\"templateCode\":\"CUP12-BODY\",\"sku\":\"" + sku + "\",\"surfaces\":"
                + "{\"BODY\":{\"background\":{\"kind\":\"none\"},\"elements\":[{\"id\":\"logo\",\"type\":\"image\","
                + "\"assetId\":\"" + logo + "\",\"naturalWidthPx\":1200,\"naturalHeightPx\":1200,\"widthMm\":30,"
                + "\"heightMm\":30,\"placement\":{\"u\":" + u + ",\"v\":" + v + ",\"rotationDeg\":0,\"scale\":1}}]}}}";
        return data(mvc.perform(put("/api/v1/designs/" + design + "/document")
                .contentType(MediaType.APPLICATION_JSON).content("{\"version\":" + version() + ",\"document\":"
                        + layout + "}"))
                .andExpect(status().isOk())).get("checksum").asText();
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

    /** The design sent for review through its project, asking nothing (BR-19, 2026-12-01). */
    private ResultActions submit() throws Exception {
        return mvc.perform(post("/api/v1/design-projects/" + project + "/review-rounds")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"designs\":[{\"id\":\"" + design + "\",\"version\":" + version() + "}]}"));
    }

    private ResultActions decide(boolean approved, String notes) throws Exception {
        return mvc.perform(post("/api/v1/designs/" + design + "/reviews").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version() + ",\"approved\":" + approved
                        + (notes == null ? "" : ",\"notes\":\"" + notes + "\"") + "}"));
    }

    private ResultActions ask(String body) throws Exception {
        return mvc.perform(post("/api/v1/designs/" + design + "/quote-requests").contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private long requests() {
        return jdbc.queryForObject("SELECT count(*) FROM design.design_quote_request WHERE draft_id = ?::uuid",
                Long.class, design);
    }

    private List<String> decisions() {
        return jdbc.queryForList("SELECT decision FROM design.design_decision WHERE draft_id = ?::uuid "
                + "ORDER BY created_at, id", String.class, design);
    }

    private static LocalDate today() {
        return LocalDate.now(BusinessCalendar.ZONE);
    }

    @Test
    void anApprovedDesignIsAskedOnItsOwnAgainWhileOpenAndAnewOnceAnswered() throws Exception {
        submit().andExpect(status().isCreated());
        // Waiting for review, a quote is asked with the project's submission (BR-25.1), not on the design.
        ask("{\"cartons\":5}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DESIGN_NOT_APPROVED"));
        as(manager, REVIEWER);
        decide(true, null).andExpect(status().isOk());
        String customerSku = recorded.matching(DesignReviewed.class, e -> e.designId().toString().equals(design))
                .getFirst().sku();

        as(owner, Set.of());
        ask("{\"cartons\":50,\"desiredDeliveryDate\":\"" + today() + "\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.designStatus").value("APPROVED"))
                .andExpect(jsonPath("$.data.customerSku").value(customerSku))
                .andExpect(jsonPath("$.data.cartons").value(50))
                .andExpect(jsonPath("$.data.status").value("OPEN"));
        assertThat(recorded.matching(DesignQuoteRequested.class, e -> e.designId().toString().equals(design)))
                .singleElement().satisfies(e -> assertThat(e.customerSku()).isEqualTo(customerSku));
        assertThat(decisions()).last().isEqualTo("QUOTE_REQUESTED");
        // Asked again while open: the same request asks the new numbers.
        String first = data(ask("{\"cartons\":60}").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cartons").value(60))).get("id").asText();
        mvc.perform(get("/api/v1/designs/" + design + "/quote-requests")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));

        // Answered, the salesperson closes it; closing it again changes nothing.
        as(sales, SALES);
        mvc.perform(post("/api/v1/design-quote-requests/" + first + "/closure")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CLOSED"))
                .andExpect(jsonPath("$.data.closedBy").value(sales.toString()));
        mvc.perform(post("/api/v1/design-quote-requests/" + first + "/closure")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.closedBy").value(sales.toString()));
        mvc.perform(post("/api/v1/design-quote-requests/" + UUID.randomUUID() + "/closure"))
                .andExpect(status().isNotFound());
        // The design's next order: a new request.
        as(owner, Set.of());
        String second = data(ask("{\"cartons\":10}").andExpect(status().isCreated())).get("id").asText();
        assertThat(second).isNotEqualTo(first);
        mvc.perform(get("/api/v1/designs/" + design + "/quote-requests")).andExpect(jsonPath("$.data.length()").value(2));

        // Nobody else asks on it, nor reads its requests.
        UUID stranger = tx.execute(s -> ReferenceRows.user(entityManager));
        as(stranger, Set.of());
        ask("{\"cartons\":5}").andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/designs/" + design + "/quote-requests")).andExpect(status().isNotFound());
        // Another customer's filter shows none of it.
        as(sales, SALES);
        mvc.perform(get("/api/v1/design-quote-requests").param("customerId", UUID.randomUUID().toString()))
                .andExpect(jsonPath("$.data.items").isEmpty());
    }

    @Test
    void theSalesStaffDoNotReadADesignWaitingForReviewThatAsksNothing() throws Exception {
        submit().andExpect(status().isCreated());
        as(sales, SALES);
        mvc.perform(get("/api/v1/designs/" + design)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/designs/" + design + "/quote-requests")).andExpect(status().isNotFound());
    }

    @Test
    void aCustomerNoLongerActiveAsksNothing() throws Exception {
        submit().andExpect(status().isCreated());
        as(manager, REVIEWER);
        decide(true, null).andExpect(status().isOk());
        tx.executeWithoutResult(s -> jdbc.update("UPDATE customer.customer SET status = 'INACTIVE' WHERE id = ?",
                customerId));

        as(owner, Set.of());
        ask("{\"cartons\":5}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("CUSTOMER_NOT_ACTIVE"));
        assertThat(requests()).isZero();
    }

    @Test
    void twoAsksAtOnceMakeOneRequest() throws Exception {
        submit().andExpect(status().isCreated());
        as(manager, REVIEWER);
        decide(true, null).andExpect(status().isOk());
        as(owner, Set.of());

        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<Integer>> asks = new java.util.ArrayList<>();
            for (int cartons : new int[] {5, 7}) {
                asks.add(pool.submit(() -> {
                    start.await();
                    return ask("{\"cartons\":" + cartons + "}").andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            List<Integer> statuses = new java.util.ArrayList<>();
            for (var answer : asks) {
                statuses.add(answer.get(30, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 200);
        } finally {
            pool.shutdownNow();
        }
        assertThat(requests()).isEqualTo(1);
    }
}
