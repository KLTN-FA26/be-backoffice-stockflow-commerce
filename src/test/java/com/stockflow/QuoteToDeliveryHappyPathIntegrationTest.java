package com.stockflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.design.PrintReadyPdf;
import com.stockflow.design.internal.domain.PrintSurface;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.support.Await;
import com.stockflow.support.HandoverFlow;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.OutcomeEvidenceUploads;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import com.stockflow.support.TestPdfs;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * The demo's main story, from the first design to the e-invoice, as the committee will see it walked (owner, 16/12:
 * the happy case must run from start to end without a fault). Over the migrated database with the demo seed, through
 * the real filter chain, permission aspect, warehouse scope and services, each step sent by the demo account whose
 * screen presses it - the permissions are the seeded role matrix, nothing granted by the test. Nothing is written into
 * the database by hand: every row comes from an endpoint (the database is only read, to find an id a screen would show).
 * The stand-ins are the browser's upload of the proof of delivery, which local storage cannot take
 * ({@link OutcomeEvidenceUploads}, as every delivery test), and the Đồng Nai printer's address, which a route asks for
 * and which the demo seed does not give it yet ({@link #givePrinterAnAddress}).
 *
 * <ol>
 *   <li>The demo customer (demo.khachhang) starts a design on the demo cup template in a new project, lays a logo out
 *       for flexo printing all round, renders its files and sends it with a quote request for 10 cartons.</li>
 *   <li>Sales (demo.sales) forward it; the Production Coordinator (demo.dieuphoi) approves it with a new customer SKU
 *       and new kept plates (a first making, 1,200,000 đ).</li>
 *   <li>Sales confirm a pricing request from it (ADR-0022); the coordinator locks its route - Kho Đồng Nai and the
 *       Đồng Nai printer - and the Accountant (demo.ketoan) enters the unit cost, freight included.</li>
 *   <li>Sales draw the quote up from the costed request: the suggested price prefilled, the plate fee line of the
 *       first making prefilled at the plates' cost and recorded as the making it charges; the price in band, the quote
 *       goes out without the Sales Manager. Sales never read a cost or a margin.</li>
 *   <li>The customer accepts; Sales convert (the order carries the plates' fee), draw the contract (half on signing,
 *       half after delivery), send it and record it signed; the Accountant records the money on signing: the order
 *       is CONFIRMED and ships from the route's warehouse (Kho Đồng Nai).</li>
 *   <li>The coordinator draws the production order up, sends it, records the producer's acceptance and the start of
 *       printing, which makes the plates at the producer; the warehouse (demo.kho.dn) receives the cartons and puts
 *       them away; the stock is held for the order.</li>
 *   <li>The warehouse manager (demo.quanly.dn) releases the order and gives demo.kho.dn the pick task; every carton is
 *       picked by its LPN, labelled and checked; the manager plans a truck, gives it a demo vehicle and driver, prints
 *       the documents and hands it over; the delivery is entered: the order is DELIVERED and its e-invoice drawn.</li>
 * </ol>
 *
 * <p>The second walk is the returning customer: Sales confirm a pricing request again from Trà Sữa Mây's last quote
 * (QT-20261202-9002), routed and costed as any. Its cup prints with kept flexo plates its first order paid for
 * (V20270420002890), so the draft carries no plate fee and goes out at once; the customer accepts and Sales convert
 * it.</p>
 *
 * <p>The third walk is a reorder of a screen-printed cup (Quán trà Lá's quote QT-...-9505, whose number carries the
 * day the database was built, so it is found by its id): screen plates are made for
 * every run, so the draft carries a plate fee prefilled at the plates' cost and still goes out without review.</p>
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
@AutoConfigureMockMvc
@TestPropertySource(properties = {"stockflow.security.enabled=true", "stockflow.catalog.projection-retry-ms=3600000",
        "stockflow.upload-inspection.enabled=false", "stockflow.notification.email.customer.enabled=false"})
class QuoteToDeliveryHappyPathIntegrationTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Duration ASYNC = Duration.ofSeconds(30);
    private static final String VARIANT_SKU = "LY-GIAY-DEMO-12OZ";
    private static final String TEMPLATE = "STD";
    private static final String RECEIVING = "DNI-RCV01";
    private static final String TSM_QUOTE = "QT-20261202-9002";
    /** Quán trà Lá's quote of the WF-05 demo (V20261222000500, order key WF5-L): md5('demo:wf05:quote:WF5-L'). */
    private static final String LA_QUOTE_KEY = "demo:wf05:quote:WF5-L";
    private static final String NEW_PLATES_COST = "1200000";
    private static final int CARTONS = 10;
    private static final String FULFILLMENT = "/api/v1/fulfillment";
    private static final String LOADS = FULFILLMENT + "/loads";
    /** What Sales Staff must never read on a quote (B2.3, R5): a cost, a margin, a markup. */
    private static final Pattern COST_KEY = Pattern.compile("(?i).*(margin|markup|unitcost|costprice|belowcost).*");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @Autowired PrintConfigs printConfigs;
    @MockitoBean JwtDecoder decoder;
    @MockitoSpyBean com.stockflow.common.storage.StagedUploads staged;
    @Autowired com.stockflow.common.storage.FileTransfers transfers;

    /** A demo account and the role it signs in with. */
    private record Account(UUID id, String role) {
    }

    private Account customer;
    private Account sales;
    private Account coordinator;
    private Account accountant;
    private Account clerk;
    private Account manager;
    private UUID customerId;
    private UUID warehouseDni;

    @BeforeEach
    void setUp() {
        OutcomeEvidenceUploads.acceptAsPdf(staged, transfers);
        customer = account("demo.khachhang", "CUSTOMER");
        sales = account("demo.sales", "SALES_STAFF");
        coordinator = account("demo.dieuphoi", "PRODUCTION_COORDINATOR");
        accountant = account("demo.ketoan", "ACCOUNTANT");
        clerk = account("demo.kho.dn", "WAREHOUSE_STAFF");
        manager = account("demo.quanly.dn", "WAREHOUSE_MANAGER");
        customerId = jdbc.queryForObject("SELECT id FROM customer.customer WHERE user_id = ?", UUID.class,
                customer.id());
        warehouseDni = jdbc.queryForObject("SELECT id FROM warehouse.warehouse WHERE prefix = 'DNI'", UUID.class);
    }

    // ---- walk 1: a new design to a delivered order ----------------------------------------------------------------

    @Test
    @DisplayName("Demo happy path: design -> approval with a new SKU -> pricing request routed and costed -> quote "
            + "in band sent without review -> accepted -> converted -> contract signed -> paid on signing -> CONFIRMED -> production order -> "
            + "receipt -> putaway -> release -> pick by LPN -> carton check -> truck planned, assigned, handed over -> "
            + "delivered -> e-invoice drawn")
    void aNewDesignGoesAllTheWayToADeliveredOrder() throws Exception {
        LocalDate today = LocalDate.now(VIETNAM);

        // 1. The customer's design, sent with its quote request.
        UUID project = UUID.fromString(ok(send(customer, body(post("/api/v1/design-projects"),
                "{\"name\":\"Quán demo - đường đi chính\"}"))).path("id").asText());
        UUID productId = jdbc.queryForObject("SELECT product_id FROM product.variants WHERE sku = ?", UUID.class,
                VARIANT_SKU);
        String design = ok(send(customer, body(post("/api/v1/designs/mine"), "{\"productId\":\"" + productId
                + "\",\"sku\":\"" + VARIANT_SKU + "\",\"templateCode\":\"" + TEMPLATE + "\",\"name\":\"Ly logo quán\","
                + "\"projectId\":\"" + project + "\"}"))).path("id").asText();
        String logo = ok(send(customer, multipart("/api/v1/designs/" + design + "/assets")
                .file(new MockMultipartFile("file", "logo.png", "image/png", png(1200, 1200))))).path("assetId").asText();
        UUID templateId = jdbc.queryForObject("SELECT id FROM product.customization_templates WHERE code = ?",
                UUID.class, TEMPLATE);
        var config = printConfigs.byId(templateId).orElseThrow();
        PrintSurface surface = PrintSurface.of(config.model(), config.printAreas().get(0));
        layOutAndRender(design, logo, surface);
        JsonNode round = ok(send(customer, body(post("/api/v1/design-projects/" + project + "/review-rounds"),
                "{\"imageRightsConfirmed\":true,\"designs\":[{\"id\":\"" + design + "\",\"version\":"
                        + designVersion(design) + "}],\"quoteRequest\":{\"lines\":[{\"designId\":\"" + design
                        + "\",\"cartons\":" + CARTONS + "}]}}")));
        UUID quoteRequest = UUID.fromString(round.path("quoteRequest").path("id").asText());
        assertThat(designStatus(design)).isEqualTo("SALES_REVIEW");

        // 2. Sales forward it; the coordinator approves it, naming the customer's SKU and the plates.
        UUID roundId = jdbc.queryForObject("SELECT round_id FROM design.design_review_round_design WHERE draft_id = "
                + "?::uuid AND outcome IS NULL", UUID.class, design);
        ok(send(sales, body(post("/api/v1/design-sales-reviews/" + roundId + "/forwardings"),
                "{\"designs\":[{\"id\":\"" + design + "\",\"version\":" + designVersion(design) + "}]}")));
        assertThat(designStatus(design)).isEqualTo("PENDING_REVIEW");
        String sku = VARIANT_SKU + "-" + design.substring(design.length() - 12).toUpperCase(Locale.ROOT);
        ok(send(coordinator, body(post("/api/v1/designs/" + design + "/reviews"), "{\"version\":"
                + designVersion(design) + ",\"approved\":true,\"customerSku\":\"" + sku
                + "\",\"plateChoice\":{\"kind\":\"NEW\",\"cost\":" + NEW_PLATES_COST + "}}")));
        assertThat(designStatus(design)).isEqualTo("APPROVED");
        assertThat(ok(send(customer, get("/api/v1/designs/" + design + "/snapshot"))).path("customerSku").asText())
                .isEqualTo(sku);

        // 3. Sales confirm the pricing request from the customer's request; the coordinator routes it, the
        // Accountant costs it.
        UUID address = jdbc.queryForObject("SELECT id FROM customer.address WHERE customer_id = ? AND type = 'SHIPPING' "
                + "ORDER BY is_default DESC, id LIMIT 1", UUID.class, customerId);
        JsonNode request = confirm("quoteRequestId=" + quoteRequest, address);
        assertThat(request.path("status").asText()).isEqualTo("AWAITING_ROUTE");
        assertThat(request.path("lines").get(0).path("sku").asText()).isEqualTo(sku);
        UUID pricingRequest = routeAndCost(request, 600);

        // 4. Sales draw the quote up from the request: the suggested price, the plate fee of a first making.
        JsonNode draft = draw(pricingRequest);
        UUID quote = UUID.fromString(draft.path("id").asText());
        assertThat(draft.path("status").asText()).isEqualTo("DRAFT");
        JsonNode line = draft.path("lines").get(0);
        assertThat(line.path("sku").asText()).isEqualTo(sku);
        assertThat(line.path("cartons").asInt()).isEqualTo(CARTONS);
        assertThat(line.path("tiers").get(0).path("unitPrice").decimalValue()).as("the suggested price, prefilled")
                .isPositive();
        JsonNode plateFee = feeOf(draft, "PLATE_FEE");
        assertThat(plateFee).as("a first making carries a plate fee line").isNotNull();
        assertThat(plateFee.path("sku").asText()).isEqualTo(sku);
        assertThat(plateFee.path("amount").decimalValue()).as("prefilled with what the plates cost")
                .isEqualByComparingTo(NEW_PLATES_COST);
        UUID plates = jdbc.queryForObject("SELECT p.id FROM ordering.plate_set p JOIN ordering.plate_set_sku k ON "
                + "k.plate_set_id = p.id WHERE k.sku = ? AND p.status <> 'RETIRED'", UUID.class, sku);
        assertThat(jdbc.queryForObject("SELECT plate_reuse || ' ' || status || ' ' || fee_state FROM ordering.plate_set "
                + "WHERE id = ?", String.class, plates)).as("kept plates, not made, owed")
                .isEqualTo("REUSABLE NOT_MADE OWED");

        JsonNode edited = okNoCost(send(sales, body(put("/api/v1/quotes/" + quote), editBody(draft))));
        JsonNode check = edited.path("priceCheck");
        assertThat(check.path("ready").asBoolean()).as("every break has a cost").isTrue();
        assertThat(check.path("needsApproval").asBoolean()).isFalse();
        assertThat(check.path("lines").get(0).path("tiers").get(0).path("verdict").asText())
                .isEqualTo("AT_OR_ABOVE_SUGGESTED");
        JsonNode sent = okNoCost(send(sales, body(post("/api/v1/quotes/" + quote + "/sending"),
                version(quoteVersion(quote)))));
        assertThat(sent.path("status").asText()).as("in band: sent without the Sales Manager").isEqualTo("SENT");
        assertThat(sent.path("priceReviewPending").asBoolean()).isFalse();
        assertThat(sent.path("priceCheck").path("snapshot").asBoolean()).as("the band frozen at sending").isTrue();
        assertThat(jdbc.queryForList("SELECT m.plate_set_id || ' ' || m.plate_cause || ' ' || m.plate_cost FROM "
                + "ordering.quote_fee_line_making m JOIN ordering.quote_fee_line f ON f.id = m.quote_fee_line_id WHERE "
                + "f.quote_id = ? AND f.kind = 'PLATE_FEE'", String.class, quote))
                .as("the plate fee charges the first making").containsExactly(plates + " NEW_DESIGN " + NEW_PLATES_COST);

        // 5. Accepted, converted, contract signed, paid on signing.
        assertThat(ok(send(customer, body(post("/api/v1/quotes/" + quote + "/acceptance"),
                version(quoteVersion(quote))))).path("status").asText()).isEqualTo("ACCEPTED");
        JsonNode converted = okNoCost(send(sales, body(post("/api/v1/quotes/" + quote + "/conversion"),
                version(quoteVersion(quote)))));
        assertThat(converted.path("status").asText()).isEqualTo("CONVERTED");
        UUID order = UUID.fromString(converted.path("convertedOrder").path("orderId").asText());
        assertThat(orderStatus(order)).isEqualTo("DRAFT");
        assertThat(jdbc.queryForMap("SELECT fee_state, fee_order_id FROM ordering.plate_set WHERE id = ?", plates))
                .as("the order carries the plates' fee").containsEntry("fee_state", "CARRIED")
                .containsEntry("fee_order_id", order);

        UUID orderLine = jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, order);
        JsonNode contract = ok(send(sales, body(post("/api/v1/orders/" + order + "/contract"), "{\"freeSampleRounds\":0,"
                + "\"deliverySchedule\":[{\"windowStart\":\"" + today.plusDays(14) + "\",\"windowEnd\":\""
                + today.plusDays(21) + "\",\"lines\":[{\"orderLineId\":\"" + orderLine + "\",\"cartons\":" + CARTONS
                + "}]}],\"paymentPlan\":[{\"name\":\"Đặt cọc khi ký\",\"milestone\":\"ON_SIGNING\",\"percent\":50,"
                + "\"dueDays\":3},{\"name\":\"Thanh toán sau giao\",\"milestone\":\"AFTER_DELIVERY\",\"percent\":50,"
                + "\"dueDays\":30,\"deliveryBatchSeq\":1}]}")));
        assertThat(contract.path("status").asText()).isEqualTo("DRAFT");
        contract = ok(send(sales, body(post("/api/v1/orders/" + order + "/contract/sending"),
                version(contract.path("version").asLong()))));
        assertThat(contract.path("status").asText()).isEqualTo("SENT");
        assertThat(orderStatus(order)).isEqualTo("PENDING_CONTRACT");
        byte[] scan = TestPdfs.blank();
        contract = ok(send(sales, multipart("/api/v1/orders/" + order + "/contract/signature")
                .file(new MockMultipartFile("file", "hop-dong-da-ky.pdf", "application/pdf", scan))
                .param("version", Long.toString(contract.path("version").asLong()))
                .param("signedOn", today.toString())));
        assertThat(contract.path("status").asText()).isEqualTo("SIGNED");
        assertThat(orderStatus(order)).as("it waits for the money on signing").isEqualTo("PENDING_PAYMENT");

        var onSigning = jdbc.queryForMap("SELECT id, amount FROM payment.installment WHERE order_id = ? AND seq = 1",
                order);
        ok(send(accountant, body(post("/api/v1/payment-receipts"), "{\"customerId\":\"" + customerId
                + "\",\"reference\":\"FT" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                .toUpperCase(Locale.ROOT) + "\",\"receivedOn\":\"" + today + "\",\"lines\":[{\"installmentId\":\""
                + onSigning.get("id") + "\",\"amount\":" + ((BigDecimal) onSigning.get("amount")).toBigInteger()
                + "}]}")));
        Await.until("the order confirmed by its receipt", ASYNC, () -> "CONFIRMED".equals(orderStatus(order))
                || "AWAITING_STOCK".equals(orderStatus(order)));
        Await.until("the order ships from the route's warehouse", ASYNC, () -> warehouseDni.equals(
                jdbc.queryForObject("SELECT shipping_warehouse_id FROM ordering.customer_order WHERE id = ?",
                        UUID.class, order)));

        // Quote rework 18/12 (L3): the order follows its locked route, read-only - the coordinator reads the
        // producers, Sales do not; nobody chooses the warehouse by hand.
        UUID producer = jdbc.queryForObject("SELECT id FROM ordering.producer WHERE code = 'INDN'", UUID.class);
        JsonNode route = ok(send(coordinator, get("/api/v1/orders/" + order + "/route")));
        assertThat(route.path("fromRoute").asBoolean()).isTrue();
        assertThat(route.at("/warehouse/id").asText()).isEqualTo(warehouseDni.toString());
        assertThat(route.at("/lines/0/producer/id").asText()).isEqualTo(producer.toString());
        JsonNode salesProducer = okNoCost(send(sales, get("/api/v1/orders/" + order + "/route"))).at("/lines/0/producer");
        assertThat(salesProducer.isNull() || salesProducer.isMissingNode())
                .as("Sales never learn the producer (D10)").isTrue();
        MockHttpServletResponse manual = send(coordinator, body(put("/api/v1/orders/" + order + "/shipping-warehouse"),
                "{\"warehouseId\":\"" + warehouseDni + "\"}"));
        assertThat(manual.getStatus()).isEqualTo(409);
        assertThat(manual.getContentAsString(StandardCharsets.UTF_8)).contains("ORDER_SHIPPING_WAREHOUSE_FROM_ROUTE");

        // 6. Production order (its producer the route's: none named), receipt, putaway.
        JsonNode production = ok(send(coordinator, body(post("/api/v1/production-orders"), "{\"salesOrderId\":\""
                + order + "\",\"deliveryBatchSeq\":1}")));
        UUID productionId = UUID.fromString(production.path("id").asText());
        assertThat(production.path("status").asText()).isEqualTo("DRAFT");
        assertThat(production.path("producerId").asText()).isEqualTo(producer.toString());
        assertThat(production.path("fromRoute").asBoolean()).isTrue();
        assertThat(production.path("lines").get(0).path("cartons").asInt()).isEqualTo(CARTONS);
        if (production.path("sampleApprovalRequired").asBoolean()) {
            production = ok(send(coordinator, body(put("/api/v1/production-orders/" + productionId), "{\"version\":"
                    + production.path("version").asLong() + ",\"producerId\":\"" + producer + "\",\"needByDate\":\""
                    + production.path("needByDate").asText() + "\",\"sampleApprovalRequired\":false,"
                    + "\"sampleWaiverReason\":\"Khách đã duyệt bản in trên file thiết kế\"}")));
        }
        production = ok(send(coordinator, body(post("/api/v1/production-orders/" + productionId + "/sending"),
                version(production.path("version").asLong()))));
        assertThat(production.path("status").asText()).isEqualTo("SENT");
        assertThat(orderStatus(order)).isEqualTo("AWAITING_STOCK");
        // A route change moving the line's producer is refused once its production order was sent (§1.4).
        UUID requestLine = jdbc.queryForObject("SELECT pricing_request_line_id FROM ordering.order_line WHERE id = ?",
                UUID.class, orderLine);
        UUID otherProducer = UUID.randomUUID();
        // Committed: the route change at the end of the flow reads it in its own transaction.
        tx.executeWithoutResult(t -> jdbc.update("INSERT INTO ordering.producer (id, code, name, channel, status, "
                + "address) VALUES (?, ?, 'Xuong in khac', 'PDF', 'ACTIVE', 'KCN Bien Hoa 2, Dong Nai')", otherProducer,
                "HP-" + otherProducer.toString().substring(24).toUpperCase(Locale.ROOT)));
        MockHttpServletResponse moved = send(coordinator, body(post("/api/v1/pricing-requests/" + pricingRequest
                + "/route-changes"), "{\"version\":" + jdbc.queryForObject("SELECT version FROM "
                + "ordering.pricing_request WHERE id = ?", Long.class, pricingRequest) + ",\"lines\":[{\"lineId\":\""
                + requestLine + "\",\"producerId\":\"" + otherProducer + "\"}],\"reason\":\"Doi xuong\"}"));
        assertThat(moved.getStatus()).isEqualTo(409);
        assertThat(moved.getContentAsString(StandardCharsets.UTF_8)).contains("ROUTE_CHANGE_PRODUCTION_SENT")
                .contains(productionId.toString());
        production = ok(send(coordinator, body(post("/api/v1/production-orders/" + productionId + "/acceptance"),
                "{\"version\":" + production.path("version").asLong() + ",\"expectedCompletionDate\":\""
                        + today.plusDays(7) + "\"}")));
        assertThat(production.path("status").asText()).isEqualTo("ACCEPTED");
        production = ok(send(coordinator, body(post("/api/v1/production-orders/" + productionId + "/production-start"),
                version(production.path("version").asLong()))));
        assertThat(production.path("status").asText()).isEqualTo("IN_PRODUCTION");
        assertThat(jdbc.queryForMap("SELECT status, holder_producer_id, fee_state FROM ordering.plate_set WHERE id = ?",
                plates)).as("the plates made at the producer, still carried by the order")
                .containsEntry("status", "IN_USE").containsEntry("holder_producer_id", producer)
                .containsEntry("fee_state", "CARRIED");

        UUID receipt = UUID.fromString(ok(send(clerk, body(post("/api/v1/goods-receipts/production"),
                "{\"productionOrderId\":\"" + productionId + "\",\"deliveryNote\":\"PX-INDN-001\"}"))).path("id")
                .asText());
        ObjectNode count = json.createObjectNode();
        ObjectNode countLine = count.putArray("lines").addObject();
        countLine.put("productionOrderLineId", production.path("lines").get(0).path("id").asText());
        countLine.put("locationCode", RECEIVING);
        ArrayNode packages = countLine.putArray("packages");
        for (int i = 0; i < CARTONS; i++) {
            packages.addObject();
        }
        ok(send(clerk, body(put("/api/v1/goods-receipts/" + receipt + "/lines"), count.toString())));
        assertThat(ok(send(clerk, post("/api/v1/goods-receipts/" + receipt + "/confirmation"))).path("status")
                .asText()).isIn("CONFIRMED", "IN_PUTAWAY");
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.production_order WHERE id = ?", String.class,
                productionId)).isEqualTo("RECEIVED");

        // The putaway tasks open after the receipt commits (GoodsReceiptConfirmed's listener).
        Await.until("one putaway task per carton", ASYNC, () -> {
            try {
                return putawayTasks(receipt).size() == CARTONS;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        JsonNode tasks = putawayTasks(receipt);
        for (JsonNode task : tasks) {
            JsonNode open = ok(send(clerk, get("/api/v1/putaway-tasks/" + task.path("id").asText())));
            assertThat(open.path("suggestions")).as("a bin is suggested for carton %s", open.path("lpn").asText())
                    .isNotEmpty();
            JsonNode done = ok(send(clerk, body(post("/api/v1/putaway-tasks/" + task.path("id").asText()
                    + "/confirmations"), "{\"locationCode\":\"" + open.path("suggestions").get(0).path("locationCode")
                    .asText() + "\",\"lpn\":\"" + open.path("lpn").asText() + "\"}")));
            assertThat(done.path("status").asText()).isEqualTo("DONE");
        }
        Await.until("the order's cartons held for it", ASYNC, () -> heldCartons(order) == CARTONS);

        // 7. Release, pick by LPN, carton check, truck, handover, delivery.
        ok(send(manager, body(post("/api/v1/orders/" + order + "/release"), "{\"warehouseId\":\"" + warehouseDni
                + "\"}")));
        UUID task = UUID.fromString(ok(send(manager, body(post(FULFILLMENT + "/tasks"), "{\"orderId\":\"" + order
                + "\",\"assignedUserId\":\"" + clerk.id() + "\"}"))).path("taskId").asText());
        ok(send(clerk, post(FULFILLMENT + "/tasks/" + task + "/picking-start")));
        for (var pick : jdbc.queryForList("SELECT id, location_code, lpn FROM fulfillment.pick_line WHERE pick_id = ? "
                + "AND status = 'OPEN' ORDER BY sequence_no, id", task)) {
            ok(send(clerk, body(post(FULFILLMENT + "/tasks/" + task + "/pick-lines/" + pick.get("id") + "/confirmation"),
                    "{\"locationCode\":\"" + pick.get("location_code") + "\",\"lpn\":\"" + pick.get("lpn") + "\"}")));
        }
        assertThat(ok(send(clerk, post(FULFILLMENT + "/tasks/" + task + "/picking-completion"))).path("pickStatus")
                .asText()).isEqualTo("PICKED");

        ok(send(clerk, post(FULFILLMENT + "/tasks/" + task + "/packing-start")));
        MockHttpServletResponse labels = send(clerk, post(FULFILLMENT + "/tasks/" + task + "/print-set")
                .header("Accept", "application/pdf, application/json"));
        assertThat(labels.getStatus()).as(labels.getContentAsString()).isEqualTo(200);
        UUID shipment = UUID.fromString(ok(send(clerk, body(post(FULFILLMENT + "/tasks/" + task
                + "/packing-completion"), "{}"))).path("shipmentId").asText());
        assertThat(orderStatus(order)).isEqualTo("PACKED");

        UUID truck = jdbc.queryForObject("SELECT id FROM fulfillment.vehicle_type WHERE code = 'TRUCK-1T25'", UUID.class);
        JsonNode plan = ok(send(manager, body(post(FULFILLMENT + "/load-plans"), "{\"requestId\":\"" + UUID.randomUUID()
                + "\",\"warehouseId\":\"" + warehouseDni + "\",\"shipmentIds\":[\"" + shipment + "\"],"
                + "\"vehicleTypeIds\":[\"" + truck + "\"],\"selectionMode\":\"SINGLE_TYPE\"}")));
        for (String step : List.of("/calculation", "/confirmation")) {
            plan = ok(send(manager, body(post(FULFILLMENT + "/load-plans/" + plan.path("loadPlanId").asText() + step),
                    "{\"expectedVersion\":" + plan.path("version").asLong() + "}")));
        }
        assertThat(plan.path("status").asText()).isEqualTo("CONFIRMED");
        String load = plan.path("vehicles").get(0).path("load").path("loadId").asText();
        UUID vehicle = jdbc.queryForObject("""
                SELECT v.id FROM fulfillment.vehicle v
                 WHERE v.warehouse_id = ? AND v.vehicle_type_id = ? AND v.status = 'AVAILABLE'
                   AND NOT EXISTS (SELECT 1 FROM fulfillment.dispatch_load l WHERE l.vehicle_id = v.id
                                     AND l.status NOT IN ('COMPLETED', 'CANCELLED'))
                 ORDER BY v.plate LIMIT 1""", UUID.class, warehouseDni, truck);
        UUID driver = jdbc.queryForObject("""
                SELECT u.id FROM identity.app_user u
                 WHERE u.username LIKE 'demo.taixe.dni.%'
                   AND NOT EXISTS (SELECT 1 FROM fulfillment.dispatch_load l WHERE l.driver_user_id = u.id
                                     AND l.status NOT IN ('COMPLETED', 'CANCELLED'))
                 ORDER BY u.username LIMIT 1""", UUID.class);
        long tripVersion = jdbc.queryForObject("SELECT version FROM fulfillment.dispatch_load WHERE id = ?::uuid",
                Long.class, load);
        ok(send(manager, body(post(LOADS + "/" + load + "/assignment"), "{\"vehicleId\":\"" + vehicle
                + "\",\"driverUserId\":\"" + driver + "\",\"version\":" + tripVersion + "}")));
        MockHttpServletResponse handover = HandoverFlow.confirm(r -> mvc.perform(signed(manager, r)), LOADS, load)
                .andReturn().getResponse();
        assertThat(handover.getStatus()).as(handover.getContentAsString()).isEqualTo(200);
        assertThat(shipmentStatus(shipment)).isEqualTo("HANDED_OVER");
        assertThat(orderStatus(order)).isEqualTo("SHIPPED");

        long shipmentVersion = jdbc.queryForObject("SELECT version FROM fulfillment.shipment WHERE id = ?", Long.class,
                shipment);
        JsonNode delivered = ok(send(manager, body(post(FULFILLMENT + "/shipments/" + shipment + "/delivery-outcome"),
                "{\"result\":\"DELIVERED\",\"version\":" + shipmentVersion + ",\"podUploadIds\":[\"" + UUID.randomUUID()
                        + "\"],\"onBehalfNote\":\"Tài xế báo qua điện thoại: khách đã nhận đủ\"}")));
        assertThat(delivered.path("shipment").path("status").asText()).isEqualTo("DELIVERED");
        Await.until("the order delivered", ASYNC, () -> "DELIVERED".equals(orderStatus(order)));
        Await.until("the delivery's e-invoice drawn up", ASYNC, () -> jdbc.queryForObject(
                "SELECT count(*) FROM invoicing.einvoice WHERE order_id = ? AND shipment_id = ?", Long.class, order,
                shipment) > 0);
        assertThat(ok(send(accountant, get("/api/v1/orders/" + order))).path("status").asText()).isEqualTo("DELIVERED");

        // Review 19/12 (V20270421009100): the production order is RECEIVED, so a route change may now move its line to
        // another producer - and the order, saved again afterwards as Hibernate saves it (every column, the producer
        // unchanged), is not judged against the new route at commit.
        JsonNode change = ok(send(coordinator, body(post("/api/v1/pricing-requests/" + pricingRequest
                + "/route-changes"), "{\"version\":" + jdbc.queryForObject("SELECT version FROM "
                + "ordering.pricing_request WHERE id = ?", Long.class, pricingRequest) + ",\"lines\":[{\"lineId\":\""
                + requestLine + "\",\"producerId\":\"" + otherProducer + "\"}],\"reason\":\"Dot sau in xuong khac\"}")));
        JsonNode applied = ok(send(accountant, body(post("/api/v1/route-changes/" + change.path("id").asText()
                + "/costing"), "{\"version\":" + change.path("version").asLong() + ",\"lines\":[{\"lineId\":\""
                + requestLine + "\",\"unitCost\":600}]}")));
        assertThat(applied.path("status").asText()).isEqualTo("APPLIED");
        assertThat(jdbc.queryForObject("SELECT status FROM ordering.production_order WHERE id = ?", String.class,
                productionId)).isEqualTo("RECEIVED");
        tx.executeWithoutResult(t -> jdbc.update("UPDATE ordering.production_order SET producer_id = producer_id, "
                + "last_modified_at = now() WHERE id = ?", productionId));
        assertThat(jdbc.queryForObject("SELECT producer_id FROM ordering.production_order WHERE id = ?", UUID.class,
                productionId)).isEqualTo(producer);
    }

    // ---- walk 2: the returning customer ---------------------------------------------------------------------------

    @Test
    @DisplayName("Demo reorder: Sales confirm a pricing request again from Trà Sữa Mây's last quote -> routed, costed "
            + "-> no plate fee (kept plates, paid) -> sent at once -> accepted -> converted to a DRAFT order")
    void aReturningCustomerReordersByRequote() throws Exception {
        UUID source = jdbc.queryForObject("SELECT id FROM ordering.quote WHERE quote_number = ?", UUID.class, TSM_QUOTE);
        UUID tsm = jdbc.queryForObject("SELECT customer_id FROM ordering.quote WHERE id = ?", UUID.class, source);
        Account tsmCustomer = new Account(jdbc.queryForObject("SELECT user_id FROM customer.customer WHERE id = ?",
                UUID.class, tsm), "CUSTOMER");

        UUID address = jdbc.queryForObject("SELECT id FROM customer.address WHERE customer_id = ? AND type = 'SHIPPING' "
                + "ORDER BY is_default DESC, id LIMIT 1", UUID.class, tsm);
        JsonNode request = confirm("fromQuoteId=" + source, address);
        assertThat(request.path("source").asText()).isEqualTo("REQUOTE");
        JsonNode draft = draw(routeAndCost(request, 600));
        UUID quote = UUID.fromString(draft.path("id").asText());
        assertThat(draft.path("status").asText()).isEqualTo("DRAFT");
        assertThat(draft.path("lines").get(0).path("sku").asText()).isEqualTo("LY-GIAY-DEMO-12OZ-TSM");
        assertThat(draft.path("lines").get(0).path("priced").asBoolean()).as("priced at the suggested price").isTrue();
        assertThat(feeOf(draft, "PLATE_FEE")).as("kept plates its first order paid for: no plate fee").isNull();

        JsonNode edited = okNoCost(send(sales, body(put("/api/v1/quotes/" + quote), editBody(draft))));
        assertThat(edited.path("priceCheck").path("needsApproval").asBoolean()).isFalse();
        assertThat(feeOf(edited, "PLATE_FEE")).isNull();
        JsonNode sent = okNoCost(send(sales, body(post("/api/v1/quotes/" + quote + "/sending"),
                version(quoteVersion(quote)))));
        assertThat(sent.path("status").asText()).isEqualTo("SENT");
        assertThat(sent.path("priceReviewPending").asBoolean()).isFalse();
        assertThat(feeOf(sent, "PLATE_FEE")).isNull();
        assertThat(ok(send(tsmCustomer, body(post("/api/v1/quotes/" + quote + "/acceptance"),
                version(quoteVersion(quote))))).path("status").asText()).isEqualTo("ACCEPTED");
        JsonNode converted = okNoCost(send(sales, body(post("/api/v1/quotes/" + quote + "/conversion"),
                version(quoteVersion(quote)))));
        assertThat(converted.path("status").asText()).isEqualTo("CONVERTED");
        UUID order = UUID.fromString(converted.path("convertedOrder").path("orderId").asText());
        assertThat(orderStatus(order)).isEqualTo("DRAFT");
    }

    // ---- walk 3: a reorder of a screen-printed cup ------------------------------------------------------------------

    @Test
    @DisplayName("Demo reorder of a screen-printed cup: a pricing request again from Quán trà Lá's quote -> plate fee "
            + "prefilled at the plates' cost -> sent at once, no review")
    void aScreenPrintedReorderCarriesItsPlateFee() throws Exception {
        UUID source = jdbc.queryForObject("SELECT id FROM ordering.quote WHERE id = md5(?)::uuid", UUID.class,
                LA_QUOTE_KEY);
        UUID la = jdbc.queryForObject("SELECT customer_id FROM ordering.quote WHERE id = ?", UUID.class, source);
        String sku = jdbc.queryForObject("SELECT sku FROM ordering.quote_line WHERE quote_id = ?", String.class, source);
        var plates = jdbc.queryForMap("SELECT p.id, p.cost, p.cause FROM ordering.plate_set p JOIN ordering.plate_set_sku k ON "
                + "k.plate_set_id = p.id WHERE k.sku = ? AND p.status <> 'RETIRED' AND p.plate_reuse = 'PER_RUN'", sku);

        UUID address = jdbc.queryForObject("SELECT id FROM customer.address WHERE customer_id = ? AND type = 'SHIPPING' "
                + "ORDER BY is_default DESC, id LIMIT 1", UUID.class, la);
        JsonNode draft = draw(routeAndCost(confirm("fromQuoteId=" + source, address), 600));
        UUID quote = UUID.fromString(draft.path("id").asText());
        JsonNode plateFee = feeOf(draft, "PLATE_FEE");
        assertThat(plateFee).as("screen plates are made for every run: a plate fee on every order").isNotNull();
        assertThat(plateFee.path("sku").asText()).isEqualTo(sku);
        assertThat(plateFee.path("amount").decimalValue()).as("prefilled with what the plates cost")
                .isEqualByComparingTo((BigDecimal) plates.get("cost")).isEqualByComparingTo("1500000");

        JsonNode edited = okNoCost(send(sales, body(put("/api/v1/quotes/" + quote), editBody(draft))));
        assertThat(edited.path("priceCheck").path("needsApproval").asBoolean()).isFalse();
        JsonNode sent = okNoCost(send(sales, body(post("/api/v1/quotes/" + quote + "/sending"),
                version(quoteVersion(quote)))));
        assertThat(sent.path("status").asText()).as("sent without the Sales Manager").isEqualTo("SENT");
        assertThat(sent.path("priceReviewPending").asBoolean()).isFalse();
        assertThat(jdbc.queryForList("SELECT m.plate_set_id || ' ' || m.plate_cause FROM ordering.quote_fee_line_making m "
                + "JOIN ordering.quote_fee_line f ON f.id = m.quote_fee_line_id WHERE f.quote_id = ?", String.class,
                quote)).as("the run's plates, charged for the cause they were entered with")
                .containsExactly(plates.get("id") + " " + plates.get("cause"));
    }

    // ---- the design's files ---------------------------------------------------------------------------------------

    /** The logo in the middle of the wall, flexo printed all round, and the three files rendered from it. */
    private void layOutAndRender(String design, String logo, PrintSurface surface) throws Exception {
        double u = (surface.uFrom() + surface.uTo()) / 2;
        double v = (surface.vFrom() + surface.vTo()) / 2;
        String layout = "{\"schemaVersion\":2,\"templateCode\":\"" + TEMPLATE + "\",\"sku\":\"" + VARIANT_SKU + "\","
                + "\"print\":{\"methodCode\":\"FLEXO\",\"layout\":\"FULL_WRAP\",\"underbase\":false,\"inks\":[]},"
                + "\"surfaces\":{\"BODY\":{\"background\":{\"kind\":\"none\"},\"elements\":[{\"id\":\"logo\","
                + "\"type\":\"image\",\"inks\":[],\"tone\":\"flat\",\"assetId\":\"" + logo + "\",\"naturalWidthPx\":1200,"
                + "\"naturalHeightPx\":1200,\"widthMm\":30,\"heightMm\":30,\"placement\":{\"u\":" + u + ",\"v\":" + v
                + ",\"rotationDeg\":0,\"scale\":1}}]}}}";
        String checksum = ok(send(customer, body(put("/api/v1/designs/" + design + "/document"), "{\"version\":"
                + designVersion(design) + ",\"document\":" + layout + "}"))).path("checksum").asText();
        render(design, "CUSTOMER_PREVIEW", "preview.png", "image/png", png(8, 8), checksum);
        render(design, "PRINT_READY", "print.pdf", "application/pdf",
                PrintReadyPdf.paperCup(surface.flatWidth(), surface.flatHeight()), checksum);
        render(design, "TECHNICAL_SPEC", "spec.pdf", "application/pdf", a4(), checksum);
    }

    private void render(String design, String role, String name, String type, byte[] bytes, String checksum)
            throws Exception {
        ok(send(customer, multipart("/api/v1/designs/" + design + "/artifacts")
                .file(new MockMultipartFile("file", name, type, bytes)).param("role", role)
                .param("documentChecksum", checksum)));
    }

    private static byte[] png(int width, int height) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    private static byte[] a4() throws Exception {
        try (var document = new PDDocument()) {
            document.addPage(new PDPage(PDRectangle.A4));
            var out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        }
    }

    // ---- the quote -------------------------------------------------------------------------------------------------

    /**
     * "Chốt yêu cầu" (HOP-DONG-API 2.4, 2.5): the form prefilled from {@code source} and confirmed as it stands, to
     * {@code address}, one delivery.
     */
    private JsonNode confirm(String source, UUID address) throws Exception {
        JsonNode prefill = okNoCost(send(sales, get("/api/v1/pricing-requests/prefill?" + source)));
        ObjectNode create = json.createObjectNode();
        create.put("requestId", UUID.randomUUID().toString());
        create.put("source", prefill.path("source").asText());
        create.put("customerId", prefill.path("customerId").asText());
        for (String key : List.of("sourceQuoteRequestId", "requotedFromQuoteId", "requotedFromOrderId")) {
            if (prefill.hasNonNull(key)) {
                create.put(key, prefill.path(key).asText());
            }
        }
        create.put("batchCount", 1);
        create.put("deliveryAddressId", address.toString());
        ArrayNode lines = create.putArray("lines");
        for (JsonNode line : prefill.path("lines")) {
            ObjectNode out = lines.addObject().put("sku", line.path("sku").asText())
                    .put("cartons", line.path("cartons").asInt());
            if (line.hasNonNull("moq") && line.path("cartons").asInt() < line.path("moq").asInt()) {
                // Owner 18/12/2026: below the SKU's MOQ is let through with Sales' note why.
                create.put("belowMoqNote", "Khach chot gia cho don nho");
            }
            if (line.hasNonNull("designId")) {
                out.put("designId", line.path("designId").asText());
            }
            out.putArray("batchCartons").add(line.path("cartons").asInt());
        }
        MockHttpServletResponse created = send(sales, body(post("/api/v1/pricing-requests"), create.toString()));
        assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
        return okNoCost(created);
    }

    /**
     * The coordinator locks the route - Kho Đồng Nai, every line to the Đồng Nai printer - and, unless the costs of an
     * identical request are reused, the Accountant enters {@code unitCost} a piece for every line: COSTED.
     */
    private UUID routeAndCost(JsonNode request, long unitCost) throws Exception {
        UUID id = UUID.fromString(request.path("id").asText());
        UUID printer = givePrinterAnAddress();
        ObjectNode route = json.createObjectNode();
        route.put("version", request.path("version").asLong());
        route.put("warehouseId", warehouseDni.toString());
        ArrayNode routed = route.putArray("lines");
        for (JsonNode line : request.path("lines")) {
            routed.addObject().put("lineId", line.path("id").asText()).put("producerId", printer.toString());
        }
        JsonNode locked = ok(send(coordinator, body(put("/api/v1/pricing-requests/" + id + "/route"),
                route.toString())));
        if ("AWAITING_COST".equals(locked.path("status").asText())) {
            ObjectNode costs = json.createObjectNode();
            costs.put("version", locked.path("version").asLong());
            costs.put("note", "Giá xưởng in Đồng Nai, gồm vận chuyển, demo");
            ArrayNode lines = costs.putArray("lines");
            for (JsonNode line : locked.path("lines")) {
                lines.addObject().put("lineId", line.path("id").asText()).put("unitCost", unitCost);
            }
            ok(send(accountant, body(post("/api/v1/pricing-requests/" + id + "/costs"), costs.toString())));
        }
        assertThat(okNoCost(send(sales, get("/api/v1/pricing-requests/" + id))).path("status").asText())
                .isEqualTo("COSTED");
        return id;
    }

    /** Sales draw the quote up from the costed request (HOP-DONG-API 6.1). */
    private JsonNode draw(UUID pricingRequest) throws Exception {
        MockHttpServletResponse drawn = send(sales, body(post("/api/v1/pricing-requests/" + pricingRequest + "/quote"),
                "{}"));
        assertThat(drawn.getStatus()).as(drawn.getContentAsString()).isEqualTo(201);
        return okNoCost(drawn);
    }

    /**
     * Stand-in until the demo seed gives the Đồng Nai printer its address (a route names only a producer with one,
     * HOP-DONG-API 9), which no endpoint of this change writes yet.
     */
    private UUID givePrinterAnAddress() {
        UUID printer = jdbc.queryForObject("SELECT id FROM ordering.producer WHERE code = 'INDN'", UUID.class);
        tx.executeWithoutResult(status -> jdbc.update("UPDATE ordering.producer SET address = 'KCN Biên Hòa 2, "
                + "Đồng Nai' WHERE id = ? AND address IS NULL", printer));
        return printer;
    }

    /** The draft as Sales save it before sending (HOP-DONG-API 6.2): each line's carton price as drawn, its plate fees. */
    private String editBody(JsonNode draft) {
        ObjectNode edit = json.createObjectNode();
        edit.put("version", draft.path("version").asLong());
        edit.put("validUntil", draft.path("validUntil").asText());
        ArrayNode lines = edit.putArray("lines");
        for (JsonNode line : draft.path("lines")) {
            lines.addObject().put("lineId", line.path("id").asText())
                    .put("cartonPrice", line.path("cartonPrice").decimalValue());
        }
        ArrayNode fees = edit.putArray("fees");
        for (JsonNode fee : draft.path("fees")) {
            if ("PLATE_FEE".equals(fee.path("kind").asText())) {
                ObjectNode out = fees.addObject().put("kind", "PLATE_FEE").put("sku", fee.path("sku").asText());
                if (fee.hasNonNull("amount")) {
                    out.put("amount", fee.path("amount").decimalValue());
                }
            }
        }
        return edit.toString();
    }

    private static JsonNode feeOf(JsonNode quote, String kind) {
        for (JsonNode fee : quote.path("fees")) {
            if (kind.equals(fee.path("kind").asText())) {
                return fee;
            }
        }
        return null;
    }

    private long quoteVersion(UUID quote) throws Exception {
        return okNoCost(send(sales, get("/api/v1/quotes/" + quote))).path("version").asLong();
    }

    // ---- reads -----------------------------------------------------------------------------------------------------

    private JsonNode putawayTasks(UUID receipt) throws Exception {
        return ok(send(clerk, get("/api/v1/putaway-tasks").param("receiptId", receipt.toString())
                .param("size", "100"))).path("items");
    }

    private Account account(String username, String role) {
        return new Account(jdbc.queryForObject("SELECT id FROM identity.app_user WHERE username = ?", UUID.class,
                username), role);
    }

    private long designVersion(String design) {
        return jdbc.queryForObject("SELECT version FROM design.design_draft WHERE id = ?::uuid", Long.class, design);
    }

    private String designStatus(String design) {
        return jdbc.queryForObject("SELECT status FROM design.design_draft WHERE id = ?::uuid", String.class, design);
    }

    private String orderStatus(UUID order) {
        return jdbc.queryForObject("SELECT status FROM ordering.customer_order WHERE id = ?", String.class, order);
    }

    private String shipmentStatus(UUID shipment) {
        return jdbc.queryForObject("SELECT status FROM fulfillment.shipment WHERE id = ?", String.class, shipment);
    }

    private long heldCartons(UUID order) {
        Long held = jdbc.queryForObject("SELECT coalesce(sum(cartons), 0) FROM inventory.stock_reservation "
                + "WHERE order_id = ? AND status = 'HELD' AND allocated_from_id IS NULL", Long.class, order);
        return held == null ? 0 : held;
    }

    // ---- HTTP ------------------------------------------------------------------------------------------------------

    private MockHttpServletRequestBuilder signed(Account account, MockHttpServletRequestBuilder request) {
        String token = UUID.randomUUID().toString();
        when(decoder.decode(token)).thenReturn(Jwt.withTokenValue(token).header("alg", "RS256")
                .subject(account.id().toString()).claim("roles", List.of(account.role())).build());
        return request.header("Authorization", "Bearer " + token);
    }

    private MockHttpServletResponse send(Account account, MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mvc.perform(signed(account, request)).andReturn().getResponse();
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        return response;
    }

    private static MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, String content) {
        return request.contentType("application/json").content(content);
    }

    private static String version(long version) {
        return "{\"version\":" + version + "}";
    }

    private static String raw(MockHttpServletResponse response) throws Exception {
        String content = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as("%s answered %s", response.getStatus(), content).isBetween(200, 299);
        return content;
    }

    /** The {@code data} of a 2xx answer; any other answer fails the step with what the server said. */
    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        return json.readTree(raw(response)).path("data");
    }

    /** {@link #ok} for an answer Sales Staff read: no key of it names a cost, a margin or a markup. */
    private JsonNode okNoCost(MockHttpServletResponse response) throws Exception {
        JsonNode answer = json.readTree(raw(response));
        List<String> leaked = new ArrayList<>();
        collectCostKeys(answer, "$", leaked);
        assertThat(leaked).as("Sales Staff read no cost or margin").isEmpty();
        return answer.path("data");
    }

    private static void collectCostKeys(JsonNode node, String path, List<String> leaked) {
        if (node.isObject()) {
            for (Iterator<String> names = node.fieldNames(); names.hasNext(); ) {
                String name = names.next();
                if (COST_KEY.matcher(name).matches()) {
                    leaked.add(path + "." + name);
                }
                collectCostKeys(node.get(name), path + "." + name, leaked);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectCostKeys(node.get(i), path + "[" + i + "]", leaked);
            }
        }
    }
}
