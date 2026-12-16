package com.stockflow.order;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository.HistoryEntry;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.service.ProducerService;
import com.stockflow.order.internal.service.ProductionOrderService;
import com.stockflow.order.internal.service.ProductionSampleService;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.order.internal.service.ShippingWarehouseService;
import com.stockflow.order.internal.service.ShippingWarehouseService.BatchCoverage;
import com.stockflow.order.internal.service.ShippingWarehouseService.Coverage;
import com.stockflow.support.ConfirmedDesigns;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.PrintSamples;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestPdfs;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;

/**
 * 4A-2 against the real database (kltn-docs 17 §4.3 steps 6-7, 12-13, §5.3; BR-05, BR-06, BR-22, BR-23, BR-24, BR-26):
 * the Production Coordinator draws a production order up for what one delivery batch of a confirmed order of a contract
 * lacks at the order's shipping warehouse and sends it to its producer - no approval step since 2026-11-20 (BR-23
 * rewritten); it is cancelled before mass printing and closed after it started.
 *
 * <p>Orders are confirmed the way production confirms them - a contract drawn up, sent and signed through
 * {@link SalesContracts} with a plan paying everything before delivery - and their shipping warehouse is chosen through
 * {@link ShippingWarehouseService}, so what a batch "lacks" is the real coverage of the holds at that warehouse, never a
 * number written into a table. Every order is 20 cartons of 50, scheduled as 12 cartons three weeks out and the other 8
 * two weeks later.</p>
 *
 * <p>Each test issues a customer SKU of its own on a design confirmed the way the design module leaves it: real bytes in
 * the (local, test) object store and a manifest adding up to the snapshot checksum. So the real {@code DesignService}
 * runs - {@code verifySnapshotForSku} when a production order is drawn up, and the byte-by-byte
 * {@code verifyForPrinting} when it is sent - instead of a mock that would agree with anything. ({@code CustomerSkuRows}
 * writes the legacy snapshot shape, which {@code verifySnapshot} refuses as unconfirmed, and a snapshot is immutable, so
 * the SKU is written here on a {@link ConfirmedDesigns} snapshot.) The SKU being the test's own also makes its stock,
 * and whether it was "produced before" (BR-24), exact whatever other tests left in the shared database.</p>
 *
 * <p>The property source and mocks are those of {@code ShippingWarehouseIntegrationTest}, so both share one context.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class ProductionOrderIntegrationTest {

    /** Order numbers of this class: one JVM, one run, never the same twice (a random pick collided). */
    private static final AtomicLong ORDER_NUMBERS = new AtomicLong(500_000);

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final int PER_CARTON = 50;
    private static final int CARTONS = 20;

    /** A warehouse of the test, its code (the prefix of its location codes) and its one pickable bin. */
    private record Warehouse(UUID id, String code, String bin) {
    }

    /** The test's own customer SKU, the confirmed design it is made to, and the key of that design's print file. */
    private record IssuedSku(String sku, UUID snapshotId, String checksum, UUID uomConversionId, String printFileKey) {
    }

    /** Created once per database, as in {@code ShippingWarehouseIntegrationTest}: more would only grow every list. */
    private static Warehouse a;
    private static Warehouse b;

    @Autowired ProductionOrderService productionOrders;
    @Autowired com.stockflow.order.internal.service.ProductionOrderLabels labels;
    @Autowired ProductionSampleService samples;
    @Autowired ProducerService producers;
    @Autowired SalesContracts contracts;
    @Autowired OrderService orders;
    @Autowired OrderRepository orderRepository;
    @Autowired ShippingWarehouseService shippingWarehouses;
    @Autowired FileStorage storage;
    @Autowired com.stockflow.common.i18n.Messages messages;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @MockitoBean JavaMailSenderImpl mail;
    // Spied as ProductionScheduleIntegrationTest spies them (#523 counts the label reads), so both share one context.
    @MockitoSpyBean com.stockflow.customer.api.CustomerService customerService;
    @MockitoSpyBean com.stockflow.design.api.SkuDesigns skuDesigns;

    private CurrentUser sales;
    private UUID coordinator;
    private UUID customerId;
    private UUID customerUser;
    private IssuedSku sku;
    private Producer producer;
    private LocalDate today;

    @BeforeEach
    void setUp() throws Exception {
        if (a == null || !exists(a) || !exists(b)) {
            a = warehouse();
            b = warehouse();
        }
        UUID salesUser = tx.execute(s -> ReferenceRows.user(entityManager));
        sales = new CurrentUser(salesUser, "sales-" + salesUser, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        coordinator = tx.execute(s -> ReferenceRows.user(entityManager));
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO customer.customer (id, full_name, email, tax_code, status, version, created_at)
                    VALUES (?, 'Production Test Co', ?, ?, 'ACTIVE', 0, NOW())""", customerId,
                    "production-" + customerId + "@example.com", "03" + (10_000_000 + ThreadLocalRandom.current()
                            .nextInt(89_999_999)));
            jdbc.update("""
                    INSERT INTO customer.customer_legal_profile (id, customer_id, registered_address,
                        representative_name, representative_title, version, created_at)
                    VALUES (?, ?, '12 Nguyen Hue, TP HCM', 'Le Van D', 'Director', 0, NOW())""",
                    Identifiers.newId(), customerId);
        });
        customerUser = PrintSamples.portalUser(jdbc, tx, entityManager, customerId);
        sku = issueSku();
        producer = producers.register(producerCode(), pdfProducer("Production test workshop"));
        today = LocalDate.now(VIETNAM);
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    private boolean exists(Warehouse warehouse) {
        return jdbc.queryForObject("SELECT count(*) FROM warehouse.warehouse WHERE id = ?", Long.class,
                warehouse.id()) == 1;
    }

    /** An active warehouse with one active, pickable bin. */
    private Warehouse warehouse() {
        UUID id = Identifiers.newId();
        String code = "P" + UUID.randomUUID().toString().replace("-", "").substring(0, 5).toUpperCase(Locale.ROOT);
        String bin = code + "-A01-1-A";
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                     version, created_at)
                    VALUES (?, ?, 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", id, "Warehouse " + code, code);
            UUID zone = Identifiers.newId();
            UUID shelf = Identifiers.newId();
            UUID level = Identifiers.newId();
            UUID location = Identifiers.newId();
            jdbc.update("INSERT INTO warehouse.zone (id, warehouse_id, name, color) VALUES (?, ?, 'Zone', '#4F81BD')",
                    zone, id);
            jdbc.update("""
                    INSERT INTO warehouse.shelf (id, warehouse_id, zone_id, code, name, x, y, width, length, rotation,
                                                 is_obstacle, pick_north, pick_east, pick_south, pick_west, status)
                    VALUES (?, ?, ?, 'A01', 'Shelf', 5, 5, 10, 1.2, 0, TRUE, FALSE, FALSE, TRUE, FALSE, 'ACTIVE')""", shelf, id, zone);
            jdbc.update("""
                    INSERT INTO warehouse.shelf_level (id, shelf_id, level_index, elevation, usable_height, max_weight)
                    VALUES (?, ?, 1, 0, 1.4, 500)""", level, shelf);
            jdbc.update("""
                    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, max_weight, is_pickable,
                                                            is_putaway_target, status)
                    VALUES (?, ?, 'BIN', ?, 250, TRUE, TRUE, 'ACTIVE')""", location, id, bin);
            jdbc.update("""
                    INSERT INTO warehouse.bin (id, level_id, location_id, code, x, y, width, length, rotation, type)
                    VALUES (?, ?, ?, 'A', 0, 0, 5, 1.2, 0, 'PALLET')""", Identifiers.newId(), level, location);
        });
        return new Warehouse(id, code, bin);
    }

    /**
     * A customer SKU as the design approval leaves it (cf. {@code CustomerSkuRows.issueOn}), but made to a design the
     * customer really confirmed - see the class comment for why.
     */
    private IssuedSku issueSku() throws Exception {
        ReferenceRows.ProductRow product = tx.execute(s -> ReferenceRows.publishedProduct(entityManager));
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE product.products SET tax_class = 'STANDARD', kind = 'CUSTOMIZABLE' WHERE id = ?",
                product.productId()));
        ConfirmedDesigns.Design design = ConfirmedDesigns.confirmedFor(storage, jdbc, tx, entityManager, customerId,
                product.productId());
        String printFileKey = jdbc.queryForObject("SELECT artifact_url FROM design.design_snapshot WHERE id = ?",
                String.class, design.snapshotId());
        return tx.execute(s -> {
            UUID variant = Identifiers.newId();
            String code = product.sku() + "-C" + variant.toString().substring(24, 28).toUpperCase(Locale.ROOT);
            jdbc.update("""
                    INSERT INTO product.customer_skus (id, product_id, variant_id, customer_id, design_snapshot_id, sku,
                        name, status, version, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'Printed cup', 'ACTIVE', 0, NOW())""",
                    variant, product.productId(), product.variantId(), customerId, design.snapshotId(), code);
            // Born with its plate set, as the approval writes it (SOAT-THIET-KE #3).
            com.stockflow.support.PlateSetRows.forSku(jdbc, variant);
            // The order of the SKU made its inventory item (owner decision Q5); the test stocks or receives it.
            UUID item = com.stockflow.support.CartonRows.item(jdbc, code);
            UUID carton = Identifiers.newId();
            jdbc.update("""
                    INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor,
                        weight_kg, length_cm, width_cm, height_cm, active, version, created_at)
                    VALUES (?, (select variant_id from inventory.inventory_items where id = ?), 'CARTON', ?, 4.2, 60, 40, 35, TRUE, 0, NOW())""",
                    carton, item, PER_CARTON);
            return new IssuedSku(code, design.snapshotId(), design.checksum(), carton, printFileKey);
        });
    }

    private static String producerCode() {
        return "PO-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private static Producer.Details pdfProducer(String name) {
        return new Producer.Details(name, null, null, null, Producer.Channel.PDF, 14, null);
    }

    /**
     * {@code units} pieces of the test's SKU free in {@code warehouse}'s bin, received a while ago: whole cartons of
     * {@link #PER_CARTON}, since every unit is in a carton (team plan 4C-2), so {@code units} is a multiple of it.
     */
    private void stock(Warehouse warehouse, int units) {
        tx.executeWithoutResult(s -> com.stockflow.support.CartonRows.stock(jdbc, sku.sku(), warehouse.bin(),
                units / PER_CARTON, PER_CARTON, null, java.time.Instant.now().minus(2, java.time.temporal.ChronoUnit.DAYS)));
    }

    /** A DRAFT order of 20 cartons of 50 at 2,000 a piece with 10% VAT - as a converted quote leaves it. */
    private UUID draftOrder() {
        return tx.execute(s -> {
            OrderLine line = Order.line(Identifiers.newId(), new Sku(sku.sku()), CARTONS * PER_CARTON,
                    Money.vnd(2_000), null).withCartons(sku.uomConversionId(), CARTONS, PER_CARTON)
                    .withTax(BigDecimal.TEN);
            Order order = Order.draft(OrderNumber.of(today, ORDER_NUMBERS.incrementAndGet()),
                    customerId, Identifiers.newId(), List.of(line), Instant.now());
            return orderRepository.save(order).id().value();
        });
    }

    private UUID lineOf(UUID orderId) {
        return jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ?", UUID.class, orderId);
    }

    private UUID batchId(UUID orderId, int seq) {
        return jdbc.queryForObject("""
                SELECT b.id FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
                 WHERE c.order_id = ? AND b.seq = ?""", UUID.class, orderId, seq);
    }

    private static SalesContracts.Installment share(String name, String milestone, String percent, Integer dueDays) {
        return new SalesContracts.Installment(name, milestone, null, new BigDecimal(percent), dueDays, null);
    }

    /** Everything paid before delivery: signing confirms the order at once. */
    private static List<SalesContracts.Installment> payBeforeDelivery() {
        return List.of(share("Before delivery", "BEFORE_DELIVERY", "100", null));
    }

    /** A deposit on signing: signed, the order waits PENDING_PAYMENT for it. */
    private static List<SalesContracts.Installment> depositOnSigning() {
        return List.of(share("Deposit", "ON_SIGNING", "30", 0), share("Rest", "BEFORE_DELIVERY", "70", null));
    }

    /** 12 cartons three weeks out, the other 8 two weeks later. */
    private List<SalesContracts.Batch> twoBatches(UUID line) {
        return List.of(
                new SalesContracts.Batch(today.plusDays(21), today.plusDays(23),
                        List.of(new SalesContracts.BatchLine(line, 12))),
                new SalesContracts.Batch(today.plusDays(35), today.plusDays(37),
                        List.of(new SalesContracts.BatchLine(line, 8))));
    }

    private <T> T asSales(Supplier<T> call) {
        return WithCurrentUser.call(sales, DataScope.ALL, call);
    }

    /** The order's contract with {@code schedule} and {@code plan}, drawn up and sent. */
    private SalesContracts.ContractView contractSent(UUID orderId, List<SalesContracts.Batch> schedule,
                                                     List<SalesContracts.Installment> plan) {
        SalesContracts.ContractView drafted = asSales(() -> contracts.create(sales, orderId,
                new SalesContracts.Draft(null, schedule, plan)));
        return asSales(() -> contracts.send(sales, orderId, drafted.version()));
    }

    /** The sent contract recorded signed today with a real one-page PDF scan. */
    private void sign(UUID orderId, SalesContracts.ContractView sent) {
        byte[] scan = TestPdfs.blank();
        asSales(() -> contracts.sign(sales, orderId, sent.version(),
                IncomingFiles.sent(List.of(new FileUpload("signed.pdf", "application/pdf", scan.length,
                        new ByteArrayInputStream(scan)))), today));
    }

    /** A new order of a contract scheduled in two batches (12 + 8 cartons), signed today and CONFIRMED by it. */
    private UUID confirmedOrder() {
        return confirmedOrder(this::twoBatches);
    }

    private UUID confirmedOrder(Function<UUID, List<SalesContracts.Batch>> schedule) {
        UUID orderId = draftOrder();
        sign(orderId, contractSent(orderId, schedule.apply(lineOf(orderId)), payBeforeDelivery()));
        assertThat(status(orderId)).as("a plan paying before delivery confirms at signing")
                .isEqualTo(OrderStatus.CONFIRMED);
        return orderId;
    }

    private OrderStatus status(UUID orderId) {
        return orders.findById(orderId).orElseThrow().status();
    }

    private Coverage choose(UUID orderId, Warehouse warehouse) {
        return shippingWarehouses.choose(orderId, warehouse.id(), sales.userId());
    }

    private ProductionOrder drawUp(UUID orderId, int batchSeq) {
        return productionOrders.drawUp(orderId, batchSeq, producer.id(), coordinator);
    }

    /** Sent to its producer by the coordinator who drew it up: SENT. */
    private ProductionOrder sent(ProductionOrder draft) {
        return productionOrders.send(draft.id(), draft.version(), coordinator);
    }

    /** Another file put under the key of the test's print file: its bytes no longer match the approved design. */
    private void changePrintFile() {
        byte[] other = ("%PDF-1.4\n% another print " + UUID.randomUUID()).getBytes(StandardCharsets.US_ASCII);
        StoredFile replacement = storage.store(FileCategory.DESIGN_RENDER, "other.pdf", "application/pdf",
                other.length, new ByteArrayInputStream(other));
        storage.copy(replacement.key(), sku.printFileKey());
    }

    private long slips(UUID productionOrderId) {
        return jdbc.queryForObject("SELECT count(*) FROM ordering.production_order_slip WHERE production_order_id = ?",
                Long.class, productionOrderId);
    }

    /** {@code ProductionOrderSent} events published for it: one row per listener, so the distinct events are counted. */
    private long sentEvents(UUID productionOrderId) {
        return jdbc.queryForObject("""
                SELECT count(DISTINCT serialized_event) FROM event_publication
                 WHERE event_type = ? AND serialized_event LIKE ?""",
                Long.class, com.stockflow.contracts.ProductionOrderSent.class.getName(), "%" + productionOrderId + "%");
    }

    /** Nothing was sent: still a DRAFT, no sender, no slip, no event. */
    private void assertNotSent(UUID productionOrderId) {
        ProductionOrder still = reread(productionOrderId);
        assertThat(still.status()).isEqualTo(ProductionOrderStatus.DRAFT);
        assertThat(still.sentBy()).isNull();
        assertThat(still.sentAt()).isNull();
        assertThat(slips(productionOrderId)).as("no slip kept").isZero();
        assertThat(sentEvents(productionOrderId)).as("nobody told").isZero();
    }

    /** As stored now - what a client reads before acting on it. */
    private ProductionOrder reread(UUID id) {
        return productionOrders.detail(id).order();
    }

    /** The draft's header as it is, with {@code lines} changed. */
    private static ProductionOrder.Draft draftOf(ProductionOrder production,
                                                 Map<UUID, ProductionOrder.LineEdit> lines) {
        return new ProductionOrder.Draft(production.producerId(), production.needByDate(),
                production.note(), production.sampleApprovalRequired(), production.sampleWaiverReason(), lines);
    }

    private static ProductionOrder.Draft withCartons(ProductionOrder production, int cartons) {
        return draftOf(production, Map.of(production.lines().get(0).orderLineId(),
                new ProductionOrder.LineEdit(cartons, production.lines().get(0).packingRequirements())));
    }

    private static ProductionOrder.Draft withSample(ProductionOrder production, boolean required, String reason) {
        return new ProductionOrder.Draft(production.producerId(), production.needByDate(),
                production.note(), required, reason, null);
    }

    /**
     * Mass printing started, as 4A-4 records it: SENT → ACCEPTED, then round 1 of its print sample approved by the
     * customer - or the coordinator's start when no sample is to be approved.
     */
    private void startMassPrinting(UUID id) {
        PrintSamples.massPrinting(productionOrders, samples, reread(id), coordinator, customerUser);
    }

    private Map<String, Object> row(UUID id) {
        return jdbc.queryForMap("SELECT * FROM ordering.production_order WHERE id = ?", id);
    }

    private void sql(String statement, Object... args) {
        tx.executeWithoutResult(s -> jdbc.update(statement, args));
    }

    /** The refusal as the back office reads it in Vietnamese ({@code GlobalExceptionHandler}). */
    private String vietnamese(BusinessException refused) {
        Locale before = org.springframework.context.i18n.LocaleContextHolder.getLocale();
        org.springframework.context.i18n.LocaleContextHolder.setLocale(Locale.forLanguageTag("vi"));
        try {
            return messages.refusal(refused.messageKey(), refused.getMessage(), refused.messageArguments());
        } finally {
            org.springframework.context.i18n.LocaleContextHolder.setLocale(before);
        }
    }

    private static ErrorCode code(Throwable e) {
        assertThat(e).isInstanceOf(BusinessException.class);
        return ((BusinessException) e).errorCode();
    }

    private void assertCancelled(ProductionOrder cancelled, String reason) {
        assertThat(cancelled.status()).isEqualTo(ProductionOrderStatus.CANCELLED);
        assertThat(cancelled.cancelledBy()).isEqualTo(coordinator);
        assertThat(cancelled.cancelledAt()).isNotNull();
        assertThat(cancelled.cancellationReason()).isEqualTo(reason);
        assertThat(row(cancelled.id())).containsEntry("status", "CANCELLED").containsEntry("cancelled_by", coordinator)
                .containsEntry("cancellation_reason", reason);
        assertThat(productionOrders.detail(cancelled.id()).history()).last().satisfies(h -> {
            assertThat(h.to()).isEqualTo(ProductionOrderStatus.CANCELLED);
            assertThat(h.reason()).isEqualTo(reason);
            assertThat(h.by()).isEqualTo(coordinator);
        });
    }

    // ---- scenarios --------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("17 §4.3 step 6, BR-05, BR-24, BR-26: drawn up for what one batch lacks at the shipping warehouse")
    void drawnUpForWhatTheBatchLacks() {
        stock(a, 12 * PER_CARTON);
        UUID orderId = confirmedOrder();
        UUID line = lineOf(orderId);
        Coverage coverage = choose(orderId, a);
        assertThat(coverage.batches()).as("the 12 held cartons cover batch 1; batch 2 lacks its 8")
                .extracting(BatchCoverage::fullyHeld).containsExactly(true, false);

        ProductionOrder drawn = drawUp(orderId, 2);

        assertThat(drawn.status()).isEqualTo(ProductionOrderStatus.DRAFT);
        assertThat(drawn.code()).as("QD-6").matches("PRD-" + today.format(DateTimeFormatter.BASIC_ISO_DATE)
                + "-\\d{4,}");
        assertThat(drawn.salesOrderId()).isEqualTo(orderId);
        assertThat(drawn.deliveryBatchId()).as("exactly one batch of the schedule").isEqualTo(batchId(orderId, 2));
        assertThat(drawn.customerId()).isEqualTo(customerId);
        assertThat(drawn.producerId()).isEqualTo(producer.id());
        assertThat(drawn.receivingWarehouseId()).as("received at the order's shipping warehouse").isEqualTo(a.id());
        assertThat(drawn.needByDate()).as("BR-26, plan 2 section B: 3 days before the batch's window").isEqualTo(today.plusDays(32));
        assertThat(drawn.drawnUpBy()).isEqualTo(coordinator);
        assertThat(drawn.sampleRequiredByDefault()).as("BR-24: the SKU was never mass printed").isTrue();
        assertThat(drawn.sampleApprovalRequired()).isTrue();
        assertThat(drawn.sampleWaiverReason()).isNull();
        assertThat(drawn.submittedAt()).isNull();
        assertThat(drawn.approvedBy()).isNull();
        assertThat(drawn.sentAt()).isNull();
        assertThat(drawn.lines()).singleElement().satisfies(l -> {
            assertThat(l.orderLineId()).isEqualTo(line);
            assertThat(l.sku()).isEqualTo(sku.sku());
            assertThat(l.cartons()).as("what batch 2 lacks").isEqualTo(8);
            assertThat(l.unitsPerCarton()).isEqualTo(PER_CARTON);
            assertThat(l.totalUnits()).isEqualTo(400);
            assertThat(l.designSnapshotId()).isEqualTo(sku.snapshotId());
            assertThat(l.printFileChecksum()).as("the approved design's checksum").isEqualTo(sku.checksum());
            assertThat(l.receivedCartons()).isZero();
        });
        assertThat(jdbc.queryForObject(
                "SELECT total_units FROM ordering.production_order_line WHERE production_order_id = ?", Integer.class,
                drawn.id())).isEqualTo(400);
        assertThat(row(drawn.id())).containsEntry("status", "DRAFT").containsEntry("receiving_warehouse_id", a.id())
                .containsEntry("sample_required_by_default", true).containsEntry("code", drawn.code());

        ProductionOrderService.Detail detail = productionOrders.detail(drawn.id());
        assertThat(detail.order().code()).isEqualTo(drawn.code());
        assertThat(detail.history()).singleElement().satisfies(h -> {
            assertThat(h.from()).isNull();
            assertThat(h.to()).isEqualTo(ProductionOrderStatus.DRAFT);
            assertThat(h.by()).isEqualTo(coordinator);
            assertThat(h.reason()).isNull();
            assertThat(h.at()).isNotNull();
        });
        assertThat(productionOrders.lacking(drawn.id())).as("its own cartons still count for it")
                .containsExactly(entry(line, 8));

        assertThatThrownBy(() -> drawUp(orderId, 1)).as("batch 1 is held in full")
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.PRODUCTION_ORDER_NOTHING_SHORT);
        assertThatThrownBy(() -> drawUp(orderId, 2)).as("the open production order brings batch 2's 8 cartons")
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.PRODUCTION_ORDER_NOTHING_SHORT);
        assertThat(ErrorCode.PRODUCTION_ORDER_NOTHING_SHORT.httpStatus()).isEqualTo(409);
        assertThat(productionOrders.ofSalesOrder(orderId)).extracting(ProductionOrder::id).containsExactly(drawn.id());
    }

    @Test
    @DisplayName("flow audit L4: the order list keeps the confirmed orders with no shipping warehouse "
            + "(awaitingShippingWarehouse), of the customers asked for (responsibleToMe) - none for an empty set")
    void listsTheOrdersAwaitingTheirWarehouse() {
        UUID waiting = confirmedOrder();
        UUID placed = confirmedOrder();
        choose(placed, a);
        UUID unsigned = draftOrder();

        List<UUID> awaiting = orders.list(new com.stockflow.order.api.ListOrdersQuery(0, 200, null, List.of(), null,
                        null, null, null, null, null, Set.of(customerId), true)).items().stream()
                .map(com.stockflow.order.api.OrderSummary::orderId).toList();
        assertThat(awaiting).contains(waiting).doesNotContain(placed, unsigned);
        assertThat(orders.list(new com.stockflow.order.api.ListOrdersQuery(0, 200, null, List.of(), null, null, null,
                null, null, null, Set.of(customerId), false)).items()).extracting(
                com.stockflow.order.api.OrderSummary::orderId).contains(waiting, placed, unsigned);
        assertThat(orders.list(new com.stockflow.order.api.ListOrdersQuery(0, 200, null, List.of(), null, null, null,
                null, null, null, Set.of(Identifiers.newId()), true)).totalElements()).as("another's customers")
                .isZero();
        assertThat(orders.list(new com.stockflow.order.api.ListOrdersQuery(0, 200, null, List.of(), null, null, null,
                null, null, null, Set.of(), true)).totalElements()).as("a caller who answers for nobody").isZero();
    }

    @Test
    @DisplayName("17 §4.3 step 6: only for a confirmed order of a contract with a shipping warehouse, from an active "
            + "producer; before Sales chose the warehouse, PRODUCTION_ORDER_AWAITING_SHIPPING_WAREHOUSE (flow audit L6)")
    void refusedWhereItDoesNotApply() {
        UUID unchosen = confirmedOrder();
        assertThatThrownBy(() -> drawUp(unchosen, 1))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCTION_ORDER_AWAITING_SHIPPING_WAREHOUSE))
                .hasMessageContaining("no shipping warehouse");
        assertThat(ErrorCode.PRODUCTION_ORDER_AWAITING_SHIPPING_WAREHOUSE.httpStatus()).isEqualTo(409);
        assertThatThrownBy(() -> drawUp(unchosen, 1)).as("asked again: refused again, the notice is not repeated")
                .extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_AWAITING_SHIPPING_WAREHOUSE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?",
                Long.class, "production-awaits-warehouse:" + unchosen))
                .as("L6: Sales are told once, though the refusal rolled the draw-up back").isPositive()
                .isEqualTo(jdbc.queryForObject("SELECT count(DISTINCT recipient_id) FROM notification.user_notification "
                        + "WHERE dedupe_key = ?", Long.class, "production-awaits-warehouse:" + unchosen));

        UUID pending = draftOrder();
        sign(pending, contractSent(pending, twoBatches(lineOf(pending)), depositOnSigning()));
        assertThat(status(pending)).as("waits for its deposit").isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThatThrownBy(() -> drawUp(pending, 1))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED))
                .hasMessageContaining("PENDING_PAYMENT");

        UUID noContract = draftOrder();
        assertThatThrownBy(() -> drawUp(noContract, 1)).extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED);
        assertThatThrownBy(() -> drawUp(Identifiers.newId(), 1)).extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.NOT_FOUND);

        UUID orderId = confirmedOrder();
        choose(orderId, a);
        assertThatThrownBy(() -> drawUp(orderId, 3)).as("the schedule has two batches")
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> productionOrders.drawUp(orderId, 1, Identifiers.newId(), coordinator))
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.PRODUCER_NOT_FOUND);
        Producer registered = producers.register(producerCode(), pdfProducer("Closed workshop"));
        Producer inactive = producers.update(registered.id(), registered.version(), pdfProducer("Closed workshop"),
                Producer.Status.INACTIVE, null);
        assertThatThrownBy(() -> productionOrders.drawUp(orderId, 1, inactive.id(), coordinator))
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.PRODUCER_INACTIVE);

        for (UUID order : List.of(unchosen, pending, noContract, orderId)) {
            assertThat(productionOrders.ofSalesOrder(order)).as("nothing was drawn up for %s", order).isEmpty();
        }
        // The same order and batch with an active producer: the refusals above were about the producer alone.
        assertThat(drawUp(orderId, 1).lines()).singleElement()
                .satisfies(l -> assertThat(l.cartons()).as("A has none of it: all 12").isEqualTo(12));
    }

    @Test
    @DisplayName("B33, BR-24: a draft is edited within what the batch lacks; the sample is waived only with a reason")
    void draftEditedWithinTheShortage() {
        UUID orderId = confirmedOrder();
        UUID line = lineOf(orderId);
        choose(orderId, a);
        ProductionOrder drawn = drawUp(orderId, 2);

        assertThatThrownBy(() -> productionOrders.edit(drawn.id(), drawn.version(), withCartons(drawn, 9)))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCTION_ORDER_EXCEEDS_SHORTAGE))
                .hasMessageContaining("lacks 8");

        LocalDate earlier = today.plusDays(30);
        ProductionOrder edited = productionOrders.edit(drawn.id(), drawn.version(), new ProductionOrder.Draft(
                producer.id(), earlier, "Deliver to dock 2", true, null,
                Map.of(line, new ProductionOrder.LineEdit(5, "LPN label on every carton"))));

        assertThat(edited.status()).isEqualTo(ProductionOrderStatus.DRAFT);
        assertThat(edited.version()).isGreaterThan(drawn.version());
        assertThat(edited.needByDate()).as("B33: editable while a draft").isEqualTo(earlier);
        assertThat(edited.note()).isEqualTo("Deliver to dock 2");
        assertThat(edited.lines()).singleElement().satisfies(l -> {
            assertThat(l.cartons()).isEqualTo(5);
            assertThat(l.totalUnits()).isEqualTo(250);
            assertThat(l.packingRequirements()).isEqualTo("LPN label on every carton");
            assertThat(l.printFileChecksum()).isEqualTo(sku.checksum());
        });
        assertThat(row(edited.id())).containsEntry("need_by_date", java.sql.Date.valueOf(earlier));

        assertThatThrownBy(() -> productionOrders.edit(drawn.id(), drawn.version(), draftOf(edited, null)))
                .as("read before the edit").extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);

        // The 3 cartons it no longer makes are lacking again: a second production order makes them.
        ProductionOrder rest = drawUp(orderId, 2);
        assertThat(rest.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(3));
        assertThatThrownBy(() -> productionOrders.edit(edited.id(), edited.version(), withCartons(edited, 6)))
                .as("the second now brings 3 of the 8").extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_EXCEEDS_SHORTAGE);

        assertThatThrownBy(() -> productionOrders.edit(edited.id(), edited.version(), withSample(edited, false, null)))
                .as("BR-24: off by default for a first production, off only with a reason")
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> productionOrders.edit(edited.id(), edited.version(), withSample(edited, false, "  ")))
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        ProductionOrder waived = productionOrders.edit(edited.id(), edited.version(),
                withSample(edited, false, "Same print as the customer's previous cups"));
        assertThat(waived.sampleApprovalRequired()).isFalse();
        assertThat(waived.sampleRequiredByDefault()).as("what the default was does not change").isTrue();
        assertThat(waived.sampleWaiverReason()).isEqualTo("Same print as the customer's previous cups");
        assertThat(waived.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(5));
        assertThat(row(waived.id())).containsEntry("sample_approval_required", false)
                .containsEntry("sample_waiver_reason", "Same print as the customer's previous cups");

        ProductionOrder back = productionOrders.edit(waived.id(), waived.version(), withSample(waived, true, null));
        assertThat(back.sampleApprovalRequired()).isTrue();
        assertThat(back.sampleWaiverReason()).as("required again, nothing is waived").isNull();

        Producer another = producers.register(producerCode(), pdfProducer("Second workshop"));
        ProductionOrder moved = productionOrders.edit(back.id(), back.version(), new ProductionOrder.Draft(
                another.id(), back.needByDate(), back.note(), true, null, null));
        assertThat(moved.producerId()).isEqualTo(another.id());
        producers.update(another.id(), another.version(), pdfProducer("Second workshop"), Producer.Status.INACTIVE,
                null);
        assertThatThrownBy(() -> productionOrders.edit(moved.id(), moved.version(), draftOf(moved, null)))
                .as("an inactive producer takes no new production order").extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCER_INACTIVE);
    }

    @Test
    @DisplayName("A13: a production order's labels name its sales order, customer, producer, receiving warehouse and "
            + "the people who drew it up, sent it and moved its status")
    void labelsNameWhatAProductionOrderRefersTo() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder sent = sent(drawUp(orderId, 2));
        List<HistoryEntry> history = productionOrders.detail(sent.id()).history();

        var found = labels.of(List.of(sent), history);

        assertThat(found.orderNumber(sent.salesOrderId())).isEqualTo(jdbc.queryForObject(
                "SELECT order_number FROM ordering.customer_order WHERE id = ?", String.class, orderId));
        assertThat(found.customer(sent.customerId()).name()).isEqualTo("Production Test Co");
        assertThat(found.producer(sent.producerId())).isEqualTo(producer.name());
        assertThat(found.warehouse(sent.receivingWarehouseId()).prefix()).isEqualTo(a.code());
        assertThat(found.warehouse(sent.receivingWarehouseId()).name()).isEqualTo("Warehouse " + a.code());
        assertThat(found.person(sent.drawnUpBy())).isEqualTo("test-" + coordinator);
        assertThat(found.person(sent.sentBy())).isEqualTo("test-" + coordinator);
        assertThat(history).isNotEmpty().allSatisfy(h -> assertThat(found.person(h.by()))
                .isEqualTo(h.by() == null ? null : "test-" + h.by()));
        assertThat(labels.of(List.of(), null).person(coordinator)).as("nothing asked, nothing read").isNull();
    }

    @Test
    @DisplayName("B33: a draft read before an edit of its lines alone is refused too (OPTIMISTIC_LOCK)")
    void lineOnlyEditMovesTheVersion() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder drawn = drawUp(orderId, 2);

        ProductionOrder edited = productionOrders.edit(drawn.id(), drawn.version(), withCartons(drawn, 5));
        assertThat(edited.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(5));
        assertThat(edited.version()).as("a change of its lines is a change of the production order: the version a "
                + "client read before it must no longer be current").isGreaterThan(drawn.version());

        // A second coordinator who read the draft before that edit must not overwrite it unseen.
        assertThatThrownBy(() -> productionOrders.edit(drawn.id(), drawn.version(), withCartons(drawn, 7)))
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        assertThat(reread(drawn.id()).lines()).singleElement()
                .satisfies(l -> assertThat(l.cartons()).isEqualTo(5));
    }

    @Test
    @DisplayName("BR-05: stock arriving after the draft is not produced again - sending checks the batch still lacks "
            + "what the production order makes")
    void shortageCheckedAgainWhenSent() {
        stock(a, 12 * PER_CARTON);
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = drawUp(orderId, 2);

        stock(a, 8 * PER_CARTON);
        assertThat(choose(orderId, a).fullyHeld()).as("the same warehouse chosen again holds what arrived")
                .isTrue();

        assertThatThrownBy(() -> sent(draft)).extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_EXCEEDS_SHORTAGE);
        assertNotSent(draft.id());
        ProductionOrder still = reread(draft.id());
        assertThatThrownBy(() -> productionOrders.edit(still.id(), still.version(), withCartons(still, 1)))
                .as("not even one carton: the batch lacks none").extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_EXCEEDS_SHORTAGE);
        assertCancelled(productionOrders.cancel(still.id(), still.version(), "covered by stock", coordinator),
                "covered by stock");
    }

    @Test
    @DisplayName("17 §4.2 step 3: goods arriving fill the earliest batch still short, so an earlier batch's production "
            + "order covers a later batch once stock covered its own")
    void earlierProductionOrderCarriesIntoLaterBatches() {
        UUID orderId = confirmedOrder();
        assertThat(choose(orderId, a).batches()).as("nothing held: both batches short")
                .extracting(BatchCoverage::fullyHeld).containsExactly(false, false);
        ProductionOrder first = drawUp(orderId, 1);
        assertThat(first.lines()).singleElement().extracting(ProductionOrder.Line::cartons).isEqualTo(12);

        stock(a, 12 * PER_CARTON);
        assertThat(choose(orderId, a).batches()).as("stock arrived for batch 1")
                .extracting(BatchCoverage::fullyHeld).containsExactly(true, false);

        assertThatThrownBy(() -> drawUp(orderId, 2))
                .as("the 12 cartons of batch 1's production order now go to batch 2's 8")
                .extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_NOTHING_SHORT);

        productionOrders.cancel(first.id(), first.version(), "covered by stock", coordinator);
        assertThat(drawUp(orderId, 2).lines()).as("without it, batch 2 lacks its 8 again").singleElement()
                .extracting(ProductionOrder.Line::cartons).isEqualTo(8);
    }

    @Test
    @DisplayName("17 §4.3 step 7: sending does what approval did - the slip kept, the producer and the warehouse told "
            + "once, the sales order waiting for stock")
    void sendingDoesWhatApprovalDid() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder drawn = drawUp(orderId, 1);

        ProductionOrder sent = sent(drawn);

        assertThat(sent.status()).isEqualTo(ProductionOrderStatus.SENT);
        assertThat(sent.sentBy()).isEqualTo(coordinator);
        assertThat(sent.sentAt()).isNotNull();
        assertThat(sent.approvedBy()).as("nobody approves it any more").isNull();
        assertThat(sent.approvedAt()).isNull();
        assertThat(sent.submittedAt()).isNull();
        Map<String, Object> stored = row(sent.id());
        assertThat(stored).containsEntry("status", "SENT").containsEntry("sent_by", coordinator)
                .containsEntry("approved_by", null).containsEntry("approved_at", null);
        assertThat(stored.get("sent_at")).isNotNull();
        assertThat(slips(sent.id())).as("the slip as sent is kept").isEqualTo(1);
        assertThat(sentEvents(sent.id())).as("ProductionOrderSent, once: the producer and the warehouse are told")
                .isEqualTo(1);
        assertThat(status(orderId)).as("BR-04: batch 1 is short and its production order is sent")
                .isEqualTo(OrderStatus.AWAITING_STOCK);
        assertThat(productionOrders.detail(sent.id()).history())
                .extracting(HistoryEntry::from, HistoryEntry::to, HistoryEntry::reason, HistoryEntry::by)
                .containsExactly(
                        tuple(null, ProductionOrderStatus.DRAFT, null, coordinator),
                        tuple(ProductionOrderStatus.DRAFT, ProductionOrderStatus.SENT, null, coordinator));

        assertThatThrownBy(() -> productionOrders.edit(sent.id(), sent.version(), draftOf(sent, null)))
                .as("B33: settled once sent").extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
        assertThatThrownBy(() -> sent(sent)).as("sent once").extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
        assertThat(sentEvents(sent.id())).isEqualTo(1);
    }

    @Test
    @DisplayName("BR-23 rewritten: the coordinator who drew a production order up sends it - no second person")
    void theDrawerSendsTheirOwnOrder() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder drawn = drawUp(orderId, 1);
        assertThat(drawn.drawnUpBy()).isEqualTo(coordinator);

        ProductionOrder sent = productionOrders.send(drawn.id(), drawn.version(), drawn.drawnUpBy());

        assertThat(sent.status()).isEqualTo(ProductionOrderStatus.SENT);
        assertThat(sent.sentBy()).isEqualTo(sent.drawnUpBy());
        assertThat(row(sent.id())).containsEntry("sent_by", coordinator).containsEntry("drawn_up_by", coordinator);
    }

    @Test
    @DisplayName("17 §4.3 step 7: the print files are re-read before it is sent; a changed file is not sent, and "
            + "nothing is stored")
    void sendingRefusesAChangedPrintFileAndStoresNothing() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = drawUp(orderId, 1);
        changePrintFile();

        assertThatThrownBy(() -> sent(draft)).extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRINT_FILE_MISMATCH);
        assertNotSent(draft.id());
        assertThat(status(orderId)).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    @DisplayName("12 BR-10: a print file gone from the store is PRINT_FILE_MISSING when sending - 409 naming the SKU, "
            + "not the 503 of a store that cannot be reached - and nothing is sent")
    void sendingRefusesAPrintFileGoneFromTheStore() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = drawUp(orderId, 1);
        storage.delete(sku.printFileKey());

        assertThatThrownBy(() -> sent(draft)).isInstanceOfSatisfying(BusinessException.class, refused -> {
            assertThat(refused.errorCode()).isEqualTo(ErrorCode.PRINT_FILE_MISSING);
            assertThat(refused.errorCode().httpStatus()).isEqualTo(409);
            assertThat(refused.details()).containsEntry("sku", sku.sku())
                    .containsEntry("missingFiles", List.of("PRINT_READY"));
            assertThat(vietnamese(refused)).startsWith("SKU " + sku.sku() + ": kho lưu trữ tệp không còn file mô tả "
                    + "thiết kế của bản thiết kế đã duyệt.").contains("khách tạo bản sửa thiết kế");
        });
        assertNotSent(draft.id());
        assertThat(status(orderId)).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    @DisplayName("12 §4.6 step 20, BR-10: a production order is not drawn up on a design whose print file is gone - "
            + "the coordinator learns it before sending")
    void drawingUpRefusesAPrintFileGoneFromTheStore() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        storage.delete(sku.printFileKey());

        assertThatThrownBy(() -> drawUp(orderId, 1)).isInstanceOfSatisfying(BusinessException.class, refused -> {
            assertThat(refused.errorCode()).isEqualTo(ErrorCode.PRINT_FILE_MISSING);
            assertThat(refused.details()).containsEntry("sku", sku.sku());
        });
        assertThat(productionOrders.ofSalesOrder(orderId)).as("nothing drawn up").isEmpty();
    }

    @Test
    @DisplayName("12 BR-10: a production order is not drawn up on a design whose print file changed: PRINT_FILE_MISMATCH")
    void drawingUpRefusesAChangedPrintFile() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        changePrintFile();

        assertThatThrownBy(() -> drawUp(orderId, 1)).isInstanceOfSatisfying(BusinessException.class, refused -> {
            assertThat(refused.errorCode()).isEqualTo(ErrorCode.PRINT_FILE_MISMATCH);
            assertThat(vietnamese(refused)).startsWith("SKU " + sku.sku() + ": file của bản thiết kế đã duyệt không "
                    + "còn khớp mã kiểm tra");
        });
        assertThat(productionOrders.ofSalesOrder(orderId)).as("nothing drawn up").isEmpty();
    }

    @Test
    @DisplayName("a stale send is refused before any download: OPTIMISTIC_LOCK even with a changed print file")
    void aStaleVersionIsRefusedBeforeAnyDownload() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder drawn = drawUp(orderId, 1);
        productionOrders.edit(drawn.id(), drawn.version(), withCartons(drawn, 10));
        // Were the files downloaded first, this would answer PRINT_FILE_MISMATCH: the version is checked before.
        changePrintFile();

        assertThatThrownBy(() -> sent(drawn)).as("read before the edit")
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        assertNotSent(drawn.id());
    }

    @Test
    @DisplayName("a producer made inactive after the draft takes no production order: refused before any download")
    void sendingRefusesAnInactiveProducer() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = drawUp(orderId, 1);
        Producer current = producers.get(producer.id());
        producers.update(current.id(), current.version(), pdfProducer("Production test workshop"),
                Producer.Status.INACTIVE, null);
        // Were the files downloaded first, this would answer PRINT_FILE_MISMATCH.
        changePrintFile();

        assertThatThrownBy(() -> sent(draft)).extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCER_INACTIVE);
        assertNotSent(draft.id());
    }

    @Test
    @DisplayName("BR-06, 17 §4.3 steps 12-13: cancelled before mass printing, closed after it started - each with a reason")
    void cancelledBeforeMassPrintingClosedAfter() {
        UUID orderId = confirmedOrder();
        choose(orderId, a);

        ProductionOrder draft = drawUp(orderId, 1);
        assertThatThrownBy(() -> productionOrders.cancel(draft.id(), draft.version(), null, coordinator))
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> productionOrders.cancel(draft.id(), draft.version(), "  ", coordinator))
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        ProductionOrder cancelledDraft = productionOrders.cancel(draft.id(), draft.version(),
                "Customer revised the design", coordinator);
        assertCancelled(cancelledDraft, "Customer revised the design");
        assertThatThrownBy(() -> productionOrders.cancel(cancelledDraft.id(), cancelledDraft.version(), "Again",
                coordinator)).as("cancelled is final").extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);

        // Cancelled, it brings nothing: the batch lacks its 12 cartons again.
        ProductionOrder again = drawUp(orderId, 1);
        assertThat(again.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(12));
        assertCancelled(productionOrders.cancel(again.id(), again.version(), "Stock came back from a return",
                coordinator), "Stock came back from a return");

        ProductionOrder sent = sent(drawUp(orderId, 1));
        assertThat(sent.status()).isEqualTo(ProductionOrderStatus.SENT);
        assertThatThrownBy(() -> productionOrders.close(sent.id(), sent.version(), "Stopped", coordinator))
                .as("closed only once mass printing started").extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
        ProductionOrder cancelledSent = productionOrders.cancel(sent.id(), sent.version(), "Sales order cancelled",
                coordinator);
        assertCancelled(cancelledSent, "Sales order cancelled");
        assertThat(productionOrders.detail(sent.id()).history()).last()
                .satisfies(h -> assertThat(h.from()).isEqualTo(ProductionOrderStatus.SENT));

        ProductionOrder printing = sent(drawUp(orderId, 1));
        startMassPrinting(printing.id());
        ProductionOrder inProduction = reread(printing.id());
        assertThat(inProduction.status()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
        assertThat(inProduction.productionStartedAt()).isNotNull();

        assertThatThrownBy(() -> productionOrders.cancel(inProduction.id(), inProduction.version(), "Too late",
                coordinator)).as("BR-06: not cancelled once mass printing started")
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
        assertThatThrownBy(() -> productionOrders.close(inProduction.id(), inProduction.version(), null, coordinator))
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        ProductionOrder closed = productionOrders.close(inProduction.id(), inProduction.version(),
                "The producer stopped before delivering anything", coordinator);

        assertThat(closed.status()).isEqualTo(ProductionOrderStatus.CLOSED);
        assertThat(closed.closedBy()).isEqualTo(coordinator);
        assertThat(closed.closedAt()).isNotNull();
        assertThat(closed.closingReason()).isEqualTo("The producer stopped before delivering anything");
        assertThat(closed.productionStartedAt()).as("when mass printing started stays known")
                .isEqualTo(inProduction.productionStartedAt());
        assertThat(row(closed.id())).containsEntry("status", "CLOSED").containsEntry("closed_by", coordinator)
                .containsEntry("closing_reason", "The producer stopped before delivering anything");
        assertThat(productionOrders.detail(closed.id()).history()).last()
                .extracting(HistoryEntry::from, HistoryEntry::to, HistoryEntry::reason, HistoryEntry::by)
                .containsExactly(ProductionOrderStatus.IN_PRODUCTION, ProductionOrderStatus.CLOSED,
                        "The producer stopped before delivering anything", coordinator);

        // Closed, it delivers nothing more; and its SKU has been mass printed - no sample by default now (BR-24).
        ProductionOrder after = drawUp(orderId, 1);
        assertThat(after.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(12));
        assertThat(after.sampleRequiredByDefault()).isFalse();
        assertThat(after.sampleApprovalRequired()).isFalse();
        ProductionOrder off = productionOrders.edit(after.id(), after.version(), withSample(after, false, null));
        assertThat(off.sampleApprovalRequired()).as("no reason needed when it was not on by default").isFalse();
    }

    @Test
    @DisplayName("BR-22: a production order not yet sent follows the shipping warehouse; a sent one locks it")
    void shippingWarehouseAndProductionOrders() {
        stock(a, 12 * PER_CARTON);

        // Stock held at A: the warehouse is locked by the holds, whatever the production orders.
        UUID holding = confirmedOrder();
        assertThat(choose(holding, a).lines()).singleElement()
                .satisfies(l -> assertThat(l.heldCartons()).isEqualTo(12));
        ProductionOrder heldDraft = drawUp(holding, 2);
        assertThatThrownBy(() -> choose(holding, b)).extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.ORDER_SHIPPING_WAREHOUSE_LOCKED);
        assertThat(reread(heldDraft.id()).receivingWarehouseId()).isEqualTo(a.id());

        // Nothing held (A's stock is the first order's): the warehouse may change, and the drafts move with it.
        UUID orderId = confirmedOrder();
        assertThat(choose(orderId, a).lines()).singleElement()
                .satisfies(l -> assertThat(l.heldCartons()).as("A's free stock is held by the other order").isZero());
        ProductionOrder draft = drawUp(orderId, 1);
        ProductionOrder other = drawUp(orderId, 2);

        Coverage atB = choose(orderId, b);

        assertThat(atB.warehouseId()).isEqualTo(b.id());
        assertThat(reread(draft.id()).receivingWarehouseId()).as("a draft is received at the new one")
                .isEqualTo(b.id());
        assertThat(reread(other.id()).receivingWarehouseId()).as("so is every draft").isEqualTo(b.id());
        assertThat(row(draft.id())).containsEntry("receiving_warehouse_id", b.id());
        assertThat(row(other.id())).containsEntry("receiving_warehouse_id", b.id()).containsEntry("status", "DRAFT");

        ProductionOrder sent = sent(reread(other.id()));
        assertThat(sent.receivingWarehouseId()).isEqualTo(b.id());

        assertThatThrownBy(() -> choose(orderId, a))
                .as("17 §4.2 step 2: a production order sent delivers to the warehouse it names")
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.ORDER_SHIPPING_WAREHOUSE_LOCKED))
                .hasMessageContaining("production order");
        assertThat(jdbc.queryForObject("SELECT shipping_warehouse_id FROM ordering.customer_order WHERE id = ?",
                UUID.class, orderId)).isEqualTo(b.id());
        assertThat(reread(draft.id()).receivingWarehouseId()).isEqualTo(b.id());
        assertThat(reread(sent.id()).receivingWarehouseId()).isEqualTo(b.id());
        assertThat(choose(orderId, b).warehouseId()).as("the same warehouse again changes nothing").isEqualTo(b.id());
    }

    @Test
    @DisplayName("17 §5.3: the database holds the edges, the sender, the historical approver rule, the append-only "
            + "history and the fixed header")
    void databaseHoldsTheRules() {
        Set<String> rows = new HashSet<>(jdbc.queryForList(
                "SELECT from_status || '>' || to_status FROM ordering.production_order_status_transition",
                String.class));
        assertThat(rows).as("the enum and the transition table are one list of edges")
                .containsExactlyInAnyOrderElementsOf(ProductionOrderStatus.edges());

        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = drawUp(orderId, 1);
        ProductionOrder sentOne = sent(drawUp(orderId, 2));

        assertThatThrownBy(() -> sql("UPDATE ordering.production_order SET status = 'RECEIVED' WHERE id = ?",
                draft.id())).isInstanceOf(DataAccessException.class).hasMessageContaining("is not a transition");
        assertThatThrownBy(() -> sql("UPDATE ordering.production_order SET status = 'PENDING_APPROVAL' WHERE id = ?",
                draft.id())).as("no approval step any more").isInstanceOf(DataAccessException.class)
                .hasMessageContaining("is not a transition");
        assertThatThrownBy(() -> sql("UPDATE ordering.production_order SET status = 'SENT', sent_at = NOW() "
                + "WHERE id = ?", draft.id())).as("sent says by whom").isInstanceOf(DataAccessException.class)
                .hasMessageContaining("ck_production_order_sent");
        assertThatThrownBy(() -> sql("UPDATE ordering.production_order SET status = 'SENT', sent_at = NOW(), "
                + "sent_by = drawn_up_by, approved_by = drawn_up_by, approved_at = NOW() WHERE id = ?", draft.id()))
                .as("an approval, where a row has one, is still by someone else")
                .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_production_order_approval");
        tx.executeWithoutResult(s -> {
            // Sent by the one who drew it up, with no approval: what the coordinator does.
            assertThat(jdbc.update("UPDATE ordering.production_order SET status = 'SENT', sent_at = NOW(), "
                    + "sent_by = drawn_up_by WHERE id = ?", draft.id())).isEqualTo(1);
            s.setRollbackOnly();
        });
        UUID someoneElse = tx.execute(s -> ReferenceRows.user(entityManager));
        assertThatThrownBy(() -> sql("UPDATE ordering.production_order SET sent_by = ? WHERE id = ?", someoneElse,
                sentOne.id())).as("who sent it is kept").isInstanceOf(DataAccessException.class)
                .hasMessageContaining("its sending is kept as written");

        assertThatThrownBy(() -> sql("UPDATE ordering.production_order SET receiving_warehouse_id = ? WHERE id = ?",
                b.id(), draft.id())).as("BR-22").isInstanceOf(DataAccessException.class)
                .hasMessageContaining("shipping warehouse");
        assertThatThrownBy(() -> sql("UPDATE ordering.production_order SET sample_approval_required = FALSE "
                + "WHERE id = ?", draft.id())).as("BR-24").isInstanceOf(DataAccessException.class)
                .hasMessageContaining("ck_production_order_sample");
        assertThatThrownBy(() -> sql("UPDATE ordering.production_order SET delivery_batch_id = ? WHERE id = ?",
                batchId(orderId, 2), draft.id())).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("does not change");
        assertThatThrownBy(() -> sql("DELETE FROM ordering.production_order WHERE id = ?", draft.id()))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("production orders are kept");
        assertThatThrownBy(() -> sql("UPDATE ordering.production_order_line SET cartons = 1 "
                + "WHERE production_order_id = ?", sentOne.id())).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("lines are not edited");

        assertThatThrownBy(() -> sql("UPDATE ordering.production_order_status_history SET reason = 'rewritten' "
                + "WHERE production_order_id = ?", sentOne.id())).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("kept as written");
        assertThatThrownBy(() -> sql("DELETE FROM ordering.production_order_status_history "
                + "WHERE production_order_id = ?", sentOne.id())).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("kept as written");

        assertThat(row(draft.id())).containsEntry("status", "DRAFT").containsEntry("receiving_warehouse_id", a.id())
                .containsEntry("sample_approval_required", true);
        assertThat(row(sentOne.id())).containsEntry("status", "SENT").containsEntry("sent_by", coordinator);
        assertThat(productionOrders.detail(sentOne.id()).history()).hasSize(2);
        assertThat(reread(sentOne.id()).lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(8));
    }

    @Test
    @DisplayName("00 §2.1, 17 §4.3: the coordinator draws up and sends, nobody approves, the Sales Manager is told, "
            + "Sales and the warehouse manager read")
    void grants() {
        assertThat(actions("PRODUCTION_COORDINATOR")).containsExactly("CREATE", "READ", "UPDATE", "VIEW_PAGE");
        assertThat(actions("SALES_MANAGER")).containsExactly("READ", "VIEW_PAGE");
        assertThat(actions("SALES_STAFF")).containsExactly("READ", "VIEW_PAGE");
        assertThat(actions("WAREHOUSE_MANAGER")).containsExactly("READ", "VIEW_PAGE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM identity.permission WHERE code = 'production-orders:APPROVE'",
                Long.class)).as("approval is retired (V20261213000200)").isZero();
        assertThat(jdbc.queryForList("""
                SELECT r.code FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.code = 'production-order-sends:READ' AND r.is_system ORDER BY 1""", String.class))
                .as("told of production orders sent").containsExactly("SALES_MANAGER", "SYSTEM_ADMIN");
    }

    private List<String> actions(String role) {
        return jdbc.queryForList("""
                SELECT p.action FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE r.code = ? AND p.resource = 'production-orders' ORDER BY 1""", String.class, role);
    }

    @Test
    @DisplayName("listed by order, status and producer; a warehouse-bound manager sees what comes to their warehouses only")
    void listedAndScopedToTheWarehouse() {
        Producer other = producers.register(producerCode(), pdfProducer("Other workshop"));
        UUID first = confirmedOrder();
        choose(first, a);
        UUID second = confirmedOrder();
        choose(second, b);
        ProductionOrder atA = drawUp(first, 1);
        ProductionOrder sentAtA = sent(productionOrders.drawUp(first, 2, other.id(), coordinator));
        ProductionOrder atB = drawUp(second, 1);

        assertThat(ids(productionOrders.list(null, null, null, first, false, 0, 50, null).items()))
                .containsExactlyInAnyOrder(atA.id(), sentAtA.id());
        assertThat(ids(productionOrders.list(null, ProductionOrderStatus.SENT, null, first, false, 0, 50, null)
                .items())).containsExactly(sentAtA.id());
        assertThat(ids(productionOrders.list(null, null, producer.id(), null, false, 0, 50, null).items()))
                .as("newest first by default").containsExactly(atB.id(), atA.id());
        assertThat(ids(productionOrders.list(a.id(), null, producer.id(), null, false, 0, 50, null).items()))
                .containsExactly(atA.id());
        assertThat(ids(productionOrders.list(null, null, other.id(), null, false, 0, 50, null).items()))
                .containsExactly(sentAtA.id());

        assertThat(jdbc.queryForObject("SELECT data_scope FROM identity.app_role WHERE code = 'WAREHOUSE_MANAGER'",
                String.class)).as("what makes the warehouse manager warehouse-bound").isEqualTo("WAREHOUSE");
        UUID managerId = tx.execute(s -> ReferenceRows.user(entityManager));
        CurrentUser managerOfB = new CurrentUser(managerId, "wm-" + managerId, Set.of(Role.WAREHOUSE_MANAGER),
                Set.of(), DataScope.WAREHOUSE, Set.of(b.code()), Set.of(b.id()));
        // DataScope.ALL is what the controller's READ endpoints declare.
        assertThat(ids(WithCurrentUser.call(managerOfB, DataScope.ALL,
                () -> productionOrders.list(null, null, producer.id(), null, false, 0, 50, null).items())))
                .containsExactly(atB.id());
        assertThat(WithCurrentUser.call(managerOfB, DataScope.ALL,
                () -> productionOrders.list(null, null, null, first, false, 0, 50, null).items())).isEmpty();
        assertThat(WithCurrentUser.call(managerOfB, DataScope.ALL, () -> productionOrders.detail(atB.id()))
                .order().id()).isEqualTo(atB.id());
        assertThatThrownBy(() -> WithCurrentUser.call(managerOfB, DataScope.ALL,
                () -> productionOrders.detail(atA.id()))).extracting(ProductionOrderIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_FOUND);
        assertThat(WithCurrentUser.call(managerOfB, DataScope.ALL, () -> productionOrders.ofSalesOrder(first)))
                .isEmpty();

        CurrentUser assignedNowhere = new CurrentUser(managerId, "wm-" + managerId, Set.of(Role.WAREHOUSE_MANAGER),
                Set.of(), DataScope.WAREHOUSE, Set.of(), Set.of());
        assertThat(WithCurrentUser.call(assignedNowhere, DataScope.ALL,
                () -> productionOrders.list(null, null, producer.id(), null, false, 0, 50, null).items()))
                .as("assigned no warehouse: sees nothing").isEmpty();
        assertThat(ids(asSales(() -> productionOrders.list(null, null, producer.id(), null, false, 0, 50, null).items())))
                .as("a caller scoped to ALL is not limited").containsExactlyInAnyOrder(atA.id(), atB.id());
    }

    // ---- plate sets (B2.0) --------------------------------------------------------------------------------------------

    private UUID skuId() {
        return jdbc.queryForObject("SELECT id FROM product.customer_skus WHERE sku = ?", UUID.class, sku.sku());
    }

    private Map<String, Object> plateSet(UUID id) {
        return jdbc.queryForMap("SELECT status, holder_producer_id, made_on, cause, company_borne FROM "
                + "ordering.plate_set WHERE id = ?", id);
    }

    private List<String> plateChanges(UUID id) {
        return jdbc.queryForList("SELECT action || ':' || coalesce(production_order_id::text, '-') FROM "
                + "ordering.plate_set_change WHERE plate_set_id = ? ORDER BY changed_at, id", String.class, id);
    }

    @Test
    @DisplayName("B2.0: a line prints with its SKU's plates not made yet; the customer approving the print sample makes "
            + "them at the producer, which keeps them")
    void platesMadeWhenTheSampleIsApproved() {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = drawUp(orderId, 1);
        assertThat(draft.sampleApprovalRequired()).as("a first print has a sample to approve").isTrue();
        assertThat(draft.lines()).singleElement().satisfies(l -> assertThat(l.plateSetId()).isEqualTo(kept));
        var plate = labels.of(List.of(draft), null).plate(kept);
        assertThat(plate.status()).isEqualTo(com.stockflow.order.internal.domain.PlateSetStatus.NOT_MADE);
        assertThat(plate.holderDiffers(producer.id())).isFalse();

        ProductionOrder printing = sent(draft);
        startMassPrinting(printing.id());

        assertThat(reread(printing.id()).status()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
        assertThat(plateSet(kept)).containsEntry("status", "IN_USE").containsEntry("holder_producer_id", producer.id())
                .containsEntry("made_on", java.sql.Date.valueOf(today));
        assertThat(plateChanges(kept)).containsExactly("CREATED:-", "MADE:" + printing.id());
    }

    @Test
    @DisplayName("B2.0: the coordinator starting mass printing makes the plates; another producer prints with them moved "
            + "there, or with new plates there the company bears")
    void platesMadeWhenMassPrintingStartsThenMovedOrMadeAgain() {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = drawUp(orderId, 1);
        ProductionOrder waived = productionOrders.edit(draft.id(), draft.version(),
                withSample(draft, false, "Mẫu đã duyệt trên file in"));
        ProductionOrder printing = sent(waived);
        startMassPrinting(printing.id());
        assertThat(row(printing.id())).containsEntry("status", "IN_PRODUCTION");
        assertThat(plateSet(kept)).containsEntry("status", "IN_USE").containsEntry("holder_producer_id", producer.id());

        // Batch 2 at another producer: the plates kept by the first are shown as kept elsewhere.
        Producer other = producers.register(producerCode(), pdfProducer("Second workshop"));
        ProductionOrder elsewhere = productionOrders.drawUp(orderId, 2, other.id(), coordinator);
        assertThat(elsewhere.lines()).singleElement().satisfies(l -> assertThat(l.plateSetId()).isEqualTo(kept));
        assertThat(labels.of(List.of(elsewhere), null).plate(kept).holderDiffers(other.id())).isTrue();

        // A plate cost without new plates is refused; new plates at that producer are a remake the company bears.
        ProductionOrder.Line line = elsewhere.lines().get(0);
        assertThatThrownBy(() -> productionOrders.edit(elsewhere.id(), elsewhere.version(), draftOf(elsewhere,
                Map.of(line.orderLineId(), new ProductionOrder.LineEdit(line.cartons(), line.packingRequirements(),
                        ProductionOrder.PlateAction.TRANSFER, new BigDecimal("900000"))))))
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        ProductionOrder.Draft remake = new ProductionOrder.Draft(elsewhere.producerId(), elsewhere.needByDate(),
                elsewhere.note(), false, "Mẫu đã duyệt ở đợt 1", Map.of(line.orderLineId(),
                new ProductionOrder.LineEdit(line.cartons(), line.packingRequirements(),
                        ProductionOrder.PlateAction.NEW_AT_PRODUCER, new BigDecimal("900000"))), coordinator);
        ProductionOrder remade = productionOrders.edit(elsewhere.id(), elsewhere.version(), remake);
        UUID fresh = remade.lines().get(0).plateSetId();
        assertThat(fresh).isNotEqualTo(kept);
        assertThat(plateSet(fresh)).containsEntry("status", "NOT_MADE").containsEntry("cause", "REMAKE_PRODUCER")
                .containsEntry("company_borne", true);

        ProductionOrder second = productionOrders.send(remade.id(), remade.version(), coordinator);
        startMassPrinting(second.id());
        assertThat(plateSet(fresh)).containsEntry("status", "IN_USE").containsEntry("holder_producer_id", other.id());
        assertThat(plateSet(kept)).as("the first producer keeps its own").containsEntry("holder_producer_id",
                producer.id());
    }

    // ---- plate sets: SOAT-CODE-2 ---------------------------------------------------------------------------------------

    @Autowired com.stockflow.order.internal.service.PlateSetService plateSetService;
    @Autowired com.stockflow.order.internal.service.DeliveryBatchService deliveryBatches;
    @Autowired com.stockflow.product.internal.service.CustomerSkuLifecycleService skuLifecycle;
    @Autowired javax.sql.DataSource dataSource;

    private long plateVersion(UUID id) {
        return jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, id);
    }

    /** The draft with its print sample waived, as a reorder of a SKU whose print the customer saw already. */
    private ProductionOrder waived(ProductionOrder draft) {
        return productionOrders.edit(draft.id(), draft.version(), withSample(draft, false, "Mẫu đã duyệt trên file in"));
    }

    private ProductionOrder accepted(ProductionOrder sent) {
        return productionOrders.accept(sent.id(), sent.version(), today.plusDays(10), null, coordinator);
    }

    /** Mass printing started by the coordinator, from ACCEPTED. */
    private ProductionOrder started(ProductionOrder accepted) {
        ProductionOrder fresh = reread(accepted.id());
        return productionOrders.startProduction(fresh.id(), fresh.version(), null, coordinator);
    }

    /** The test SKU's plates replaced by a kept set made at the test's producer on {@code madeOn}. */
    private UUID keptSince(LocalDate madeOn) {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        tx.executeWithoutResult(s -> com.stockflow.support.PlateSetRows.made(jdbc, kept, producer.id(), madeOn));
        return kept;
    }

    private static void assertPlatesRefused(Throwable thrown, UUID set) {
        assertThat(code(thrown)).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
        assertThat(((BusinessException) thrown).details()).containsEntry("plateSetId", set);
    }

    @Test
    @DisplayName("SOAT-CODE-2 #1: a production order is not sent with plates expired by their idle months; once the "
            + "coordinator says they are still good, it is, and its start records nothing more")
    void expiredPlatesAreNotSentUntilExtended() {
        Integer idle = jdbc.queryForObject("SELECT plate_idle_months FROM product.print_methods WHERE code = 'FLEXO'",
                Integer.class);
        UUID kept = keptSince(today.minusMonths(idle).minusDays(5));
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = waived(drawUp(orderId, 1));
        assertThat(draft.lines()).singleElement().satisfies(l -> assertThat(l.plateSetId()).isEqualTo(kept));
        assertThat(labels.of(List.of(draft), null).plate(kept).expired()).as("shown expired at the draw-up").isTrue();

        assertThatThrownBy(() -> sent(draft)).satisfies(e -> {
            assertPlatesRefused(e, kept);
            assertThat(((BusinessException) e).details()).containsEntry("expired", true);
        });
        assertNotSent(draft.id());

        plateSetService.extend(kept, plateVersion(kept), today.plusMonths(2), null, "Còn tốt, xưởng đã kiểm", coordinator);
        started(accepted(sent(reread(draft.id()))));
        assertThat(plateChanges(kept)).containsExactly("CREATED:-", "MADE:-", "EXTENDED:-");
    }

    @Test
    @DisplayName("SOAT-CODE-2 #1: plates marked worn after the production order was sent stop its start; made again, "
            + "the order prints with the new plates, made by its start")
    void wornPlatesStopTheStartUntilMadeAgain() {
        UUID kept = keptSince(today.minusMonths(1));
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder accepted = accepted(sent(waived(drawUp(orderId, 1))));
        plateSetService.retire(kept, plateVersion(kept), com.stockflow.order.internal.domain.PlateRetiredKind.WORN,
                "Mòn sau đợt trước", coordinator);

        assertThatThrownBy(() -> started(accepted)).satisfies(e -> assertPlatesRefused(e, kept));
        assertThat(row(accepted.id())).containsEntry("status", "ACCEPTED");

        UUID remade = plateSetService.remake(kept, plateVersion(kept),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("1300000"), false, null, null, null,
                coordinator).id();
        assertThat(reread(accepted.id()).lines()).singleElement()
                .satisfies(l -> assertThat(l.plateSetId()).as("the remake takes the old set's place").isEqualTo(remade));
        started(accepted);
        assertThat(plateSet(remade)).containsEntry("status", "IN_USE").containsEntry("holder_producer_id", producer.id());
    }

    @Test
    @DisplayName("SOAT-CODE-12 F1 (C5): the customer's remake made by an order signed before it was decided stays owed - "
            + "made at the start, still OWED, the order's Sales and the managers told once per order and making")
    void aRemakeMadeByAnOrderSignedBeforeItStaysOwed() {
        UUID kept = keptSince(today.minusMonths(1));
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder accepted = accepted(sent(waived(drawUp(orderId, 1))));
        plateSetService.retire(kept, plateVersion(kept), com.stockflow.order.internal.domain.PlateRetiredKind.WORN,
                "Mòn sau đợt trước", coordinator);
        UUID remade = plateSetService.remake(kept, plateVersion(kept),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("1300000"), false, null,
                null, null, coordinator).id();
        assertThat(feeState(remade)).as("born owed: the customer's, no order carries it").isEqualTo("OWED");
        String managers = "plate-making-unpaid:" + remade + ":" + orderId + ":managers";
        com.stockflow.support.Await.until("the order needing the remake told", java.time.Duration.ofSeconds(20),
                () -> jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?",
                        Long.class, managers) > 0);
        long told = jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?",
                Long.class, managers);

        started(accepted);
        assertThat(plateSet(remade)).containsEntry("status", "IN_USE");
        assertThat(feeState(remade)).as("made, and still nobody pays for it: the next quote charges it")
                .isEqualTo("OWED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE dedupe_key = ?",
                Long.class, managers)).as("made by the same order: no second notice").isEqualTo(told);
    }

    @Test
    @DisplayName("SOAT-CODE-2 #2: plates retired while a production order is a draft leave the draft editable and its "
            + "batch's window movable by Sales; only sending it waits for new plates")
    void retiredPlatesLeaveDraftsEditable() {
        UUID kept = keptSince(today.minusMonths(1));
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = drawUp(orderId, 1);
        plateSetService.retire(kept, plateVersion(kept),
                com.stockflow.order.internal.domain.PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP, "Xưởng làm mất",
                coordinator);

        ProductionOrder edited = productionOrders.edit(draft.id(), draft.version(), withCartons(draft, 10));
        assertThat(edited.lines()).singleElement().satisfies(l -> {
            assertThat(l.cartons()).isEqualTo(10);
            assertThat(l.plateSetId()).as("no other set to print with: it waits on the retired one").isEqualTo(kept);
        });
        UUID consent = com.stockflow.support.ChatRows.message(jdbc, tx, customerId, orderId, "CUSTOMER");
        asSales(() -> deliveryBatches.changeWindow(sales, orderId, batchId(orderId, 1),
                new com.stockflow.order.internal.service.DeliveryBatchService.WindowChange(today.plusDays(26),
                        today.plusDays(28), com.stockflow.order.internal.domain.WindowChangeReason.CUSTOMER_REQUEST,
                        "Khách lùi lịch", null, consent)));
        assertThat(reread(draft.id()).needByDate()).as("the draft followed the window")
                .isAfter(draft.needByDate());

        assertThatThrownBy(() -> sent(reread(draft.id()))).satisfies(e -> assertPlatesRefused(e, kept));
        UUID remade = plateSetService.remake(kept, plateVersion(kept),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORKSHOP, new BigDecimal("1100000"), false, null, null,
                null, coordinator).id();
        assertThat(sent(reread(draft.id())).lines().get(0).plateSetId()).isEqualTo(remade);
    }

    @Test
    @DisplayName("SOAT-CODE-2 #2: plates retired while another set of the SKU is kept elsewhere: the draft prints with "
            + "that one, moved to its producer when it goes into production")
    void retiredPlatesGiveWayToAnotherKeptSet() {
        UUID kept = keptSince(today.minusMonths(1));
        Producer other = producers.register(producerCode(), pdfProducer("Second workshop"));
        UUID second = tx.execute(s -> com.stockflow.support.PlateSetRows.keptAt(jdbc, sku.sku(), other.id(),
                today.minusMonths(2)));
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder draft = drawUp(orderId, 1);
        assertThat(draft.lines().get(0).plateSetId()).as("the set kept at the producer").isEqualTo(kept);

        plateSetService.retire(kept, plateVersion(kept), com.stockflow.order.internal.domain.PlateRetiredKind.WORN,
                "Mòn", coordinator);
        assertThat(reread(draft.id()).lines().get(0).plateSetId()).isEqualTo(second);

        started(accepted(sent(waived(reread(draft.id())))));
        assertThat(plateSet(second)).containsEntry("status", "IN_USE").containsEntry("holder_producer_id", producer.id());
    }

    @Test
    @DisplayName("SOAT-CODE-2 #4: a SKU made obsolete while an order of it waits for production keeps its plates: the "
            + "order is still produced")
    void anObsoleteSkuStillPrintsForItsOrders() {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        skuLifecycle.obsolete(skuId());
        plateSetService.skuRetired(sku.sku());   // what the listener runs after the commit; idempotent
        assertThat(plateSet(kept)).containsEntry("status", "NOT_MADE");

        ProductionOrder draft = drawUp(orderId, 1);
        assertThat(draft.lines()).singleElement().satisfies(l -> assertThat(l.plateSetId()).isEqualTo(kept));
    }

    @Test
    @DisplayName("SOAT-CODE-2 #8: a production order going into production at a producer that already keeps plates of "
            + "the SKU prints with those, and the plates kept elsewhere stay where they are")
    void startedWherePlatesOfTheSkuAreKeptAlready() {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        Producer other = producers.register(producerCode(), pdfProducer("Second workshop"));
        UUID first = confirmedOrder();
        choose(first, a);
        started(accepted(sent(waived(drawUp(first, 1)))));
        assertThat(plateSet(kept)).containsEntry("holder_producer_id", producer.id());

        UUID second = confirmedOrder();
        choose(second, a);
        ProductionOrder movedThere = accepted(sent(waived(productionOrders.drawUp(second, 1, other.id(), coordinator))));
        assertThat(movedThere.lines().get(0).plateSetId()).as("to be moved there at its start").isEqualTo(kept);

        ProductionOrder elsewhere = productionOrders.drawUp(first, 2, other.id(), coordinator);
        ProductionOrder.Line line = elsewhere.lines().get(0);
        ProductionOrder remade = productionOrders.edit(elsewhere.id(), elsewhere.version(), new ProductionOrder.Draft(
                elsewhere.producerId(), elsewhere.needByDate(), elsewhere.note(), false, "Mẫu đã duyệt ở đợt 1",
                Map.of(line.orderLineId(), new ProductionOrder.LineEdit(line.cartons(), line.packingRequirements(),
                        ProductionOrder.PlateAction.NEW_AT_PRODUCER, new BigDecimal("900000"))), coordinator));
        UUID fresh = remade.lines().get(0).plateSetId();
        started(accepted(sent(remade)));
        assertThat(plateSet(fresh)).containsEntry("status", "IN_USE").containsEntry("holder_producer_id", other.id());

        started(movedThere);
        assertThat(row(movedThere.id())).containsEntry("status", "IN_PRODUCTION");
        assertThat(reread(movedThere.id()).lines().get(0).plateSetId()).as("printed with the plates kept there")
                .isEqualTo(fresh);
        assertThat(plateSet(kept)).containsEntry("holder_producer_id", producer.id());
    }

    @Test
    @DisplayName("SOAT-CODE-2 #7: two production orders of two orders going into production at once on plates not made "
            + "yet: the first makes them, the second moves them - no optimistic-lock failure")
    void twoStartsOnPlatesNotMadeYet() throws Exception {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        Producer other = producers.register(producerCode(), pdfProducer("Second workshop"));
        UUID first = confirmedOrder();
        choose(first, a);
        UUID second = confirmedOrder();
        choose(second, a);
        ProductionOrder one = accepted(sent(waived(drawUp(first, 1))));
        ProductionOrder two = accepted(sent(waived(productionOrders.drawUp(second, 1, other.id(), coordinator))));
        assertThat(List.of(one.lines().get(0).plateSetId(), two.lines().get(0).plateSetId())).containsOnly(kept);

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                "plate-set:" + sku.sku(), List.of(() -> started(one), () -> started(two)));

        assertThat(outcomes).containsOnlyNulls();
        assertThat(plateSet(kept)).containsEntry("status", "IN_USE").containsEntry("holder_producer_id", other.id());
        assertThat(plateChanges(kept)).containsExactly("CREATED:-", "MADE:" + one.id(), "TRANSFERRED:" + two.id());
    }

    /**
     * Two orders of the test SKU printing with plates not made yet: the first carries their fee (as its quote's
     * conversion records it) and is then cancelled, the second's production order is accepted. What the race between
     * giving the fee back and the second's start needs.
     */
    private record FeeRace(UUID set, UUID cancelled, ProductionOrder other) {
    }

    private FeeRace feeRace() {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        UUID first = confirmedOrder();
        choose(first, a);
        UUID second = confirmedOrder();
        choose(second, a);
        ProductionOrder other = accepted(sent(waived(drawUp(second, 1))));
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE ordering.plate_set SET fee_order_id = ?, fee_state = 'CARRIED' WHERE id = ?", first,
                    kept);
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
                    VALUES (gen_random_uuid(), ?, 'FEE_RECORDED', 'the quote''s conversion', ?,
                            NOW() - INTERVAL '1 day')""", kept,
                    coordinator);
            jdbc.update("""
                    UPDATE ordering.customer_order SET status = 'CANCELLED', cancellation_reason = 'test',
                           cancellation_reason_code = 'OTHER' WHERE id = ?""", first);
        });
        return new FeeRace(kept, first, other);
    }

    @Test
    @DisplayName("SOAT-CODE-8 BLOCKER race: the fee given back first, the other order's start second - the plates are "
            + "made with no order carrying them (UNPAID_MAKING next, borne by the company meanwhile); no deadlock")
    void aFeeGivenBackBeforeTheOtherOrdersStart() throws Exception {
        FeeRace race = feeRace();

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                "plate-set:" + sku.sku(), List.of(() -> plateSetService.releaseFees(race.cancelled()),
                        () -> started(race.other())));

        assertThat(outcomes).containsOnlyNulls();
        assertThat(plateSet(race.set())).containsEntry("status", "IN_USE");
        assertThat(jdbc.queryForObject("SELECT fee_order_id FROM ordering.plate_set WHERE id = ?", UUID.class,
                race.set())).as("nobody carries the making").isNull();
        assertThat(feeState(race.set())).as("owed: the next quote charges it (C5)").isEqualTo("OWED");
        assertThat(plateChanges(race.set())).containsExactlyInAnyOrder("CREATED:-", "FEE_RECORDED:-",
                "FEE_RELEASED:-", "MADE:" + race.other().id());
    }

    private String feeState(UUID set) {
        return jdbc.queryForObject("SELECT fee_state FROM ordering.plate_set WHERE id = ?", String.class, set);
    }

    @Test
    @DisplayName("SOAT-CODE-12 F5 race: the other order's start first, the fee given back second - the start gives back "
            + "the cancelled carrier's fee under the plate locks before it makes the plates, so both orders end the "
            + "same: the making owed, given back once; no deadlock")
    void theOtherOrdersStartBeforeTheFeeIsGivenBack() throws Exception {
        FeeRace race = feeRace();
        java.util.concurrent.atomic.AtomicInteger released = new java.util.concurrent.atomic.AtomicInteger(-1);

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                "plate-set:" + sku.sku(), List.of(() -> started(race.other()),
                        () -> released.set(plateSetService.releaseFees(race.cancelled()))));

        assertThat(outcomes).containsOnlyNulls();
        assertThat(released.get()).as("the start gave it back already").isZero();
        assertThat(plateSet(race.set())).containsEntry("status", "IN_USE");
        assertThat(jdbc.queryForObject("SELECT fee_order_id FROM ordering.plate_set WHERE id = ?", UUID.class,
                race.set())).as("a cancelled order carries nothing").isNull();
        assertThat(feeState(race.set())).isEqualTo("OWED");
        assertThat(plateChanges(race.set())).containsExactlyInAnyOrder("CREATED:-", "FEE_RECORDED:-",
                "FEE_RELEASED:-", "MADE:" + race.other().id());
    }

    // ---- QUYET-DINH-16-12 C6: a making follows the order that pays for it until the plates exist ----------------------

    /** Order {@code orderId} carries set {@code set}'s making, as its quote's conversion records it. Committed. */
    private void carriedBy(UUID set, UUID orderId) {
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE ordering.plate_set SET fee_order_id = ?, fee_state = 'CARRIED' WHERE id = ?", orderId,
                    set);
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
                    VALUES (gen_random_uuid(), ?, 'FEE_RECORDED', 'the quote''s conversion', ?,
                            NOW() - INTERVAL '1 day')""", set, coordinator);
        });
    }

    private UUID feeOrder(UUID set) {
        return jdbc.queryForObject("SELECT fee_order_id FROM ordering.plate_set WHERE id = ?", UUID.class, set);
    }

    private List<String> feeChanges(UUID set) {
        return jdbc.queryForList("SELECT action FROM ordering.plate_set_change WHERE plate_set_id = ? AND action LIKE "
                + "'FEE_%' ORDER BY changed_at, id", String.class, set);
    }

    @Test
    @DisplayName("SOAT-CODE-13 N2: plates never made, whose making a live order pays for, retired and made again as the "
            + "customer's - the new set carries that order, the retired one nothing; nobody pays twice")
    void aNeverMadeSetMadeAgainTakesOverItsCarrier() {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        UUID orderId = confirmedOrder();
        carriedBy(kept, orderId);
        plateSetService.retire(kept, plateVersion(kept), com.stockflow.order.internal.domain.PlateRetiredKind.OTHER,
                "Film damaged, made again", coordinator);

        var remade = plateSetService.remake(kept, plateVersion(kept),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("1500000"), false, null,
                null, null, coordinator);

        assertThat(remade.feeState()).isEqualTo(com.stockflow.order.internal.domain.PlateFeeState.CARRIED);
        assertThat(feeOrder(remade.id())).as("born carried by the same order").isEqualTo(orderId);
        assertThat(feeOrder(kept)).as("the retired set carries nothing").isNull();
        assertThat(feeState(kept)).isEqualTo("OWED");
        assertThat(feeChanges(remade.id())).containsExactly("FEE_RECORDED");
        assertThat(feeChanges(kept)).containsExactly("FEE_RECORDED", "FEE_RELEASED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification.user_notification WHERE dedupe_key LIKE ?",
                Long.class, "plate-making-unpaid:" + remade.id() + "%")).as("carried: nobody is told it is unpaid")
                .isZero();
    }

    @Test
    @DisplayName("SOAT-CODE-13 N2: a PARTIAL set never made, carried by a live order and retired for its own plates, "
            + "replaced by a full set - the full set carries that order, the PARTIAL set nothing")
    void aFullSetOfANeverMadePartialTakesOverItsCarrier() {
        PartialWorld world = partialWorld();
        UUID orderId = confirmedOrder();
        carriedBy(world.partial(), orderId);
        plateSetService.retire(world.partial(), plateVersion(world.partial()),
                com.stockflow.order.internal.domain.PlateRetiredKind.OTHER, "Faulty design file", coordinator);

        var full = plateSetService.fullSet(world.partial(), plateVersion(world.partial()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("2000000"), null,
                coordinator);

        assertThat(full.feeState()).isEqualTo(com.stockflow.order.internal.domain.PlateFeeState.CARRIED);
        assertThat(feeOrder(full.id())).isEqualTo(orderId);
        assertThat(feeOrder(world.partial())).isNull();
        assertThat(feeChanges(full.id())).containsExactly("FEE_RECORDED");
        assertThat(feeChanges(world.partial())).containsExactly("FEE_RECORDED", "FEE_RELEASED");
    }

    @Test
    @DisplayName("SOAT-CODE-13 N2: a remake of plates never made whose carrier was cancelled takes nothing over - the "
            + "new making is owed")
    void aRemakeTakesNoCancelledCarrierOver() {
        FeeRace race = feeRace();
        plateSetService.retire(race.set(), plateVersion(race.set()),
                com.stockflow.order.internal.domain.PlateRetiredKind.OTHER, "Film damaged", coordinator);
        var remade = plateSetService.remake(race.set(), plateVersion(race.set()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("1500000"), false, null,
                null, null, coordinator);
        assertThat(remade.feeState()).isEqualTo(com.stockflow.order.internal.domain.PlateFeeState.OWED);
        assertThat(feeOrder(race.set())).as("left on the retired set, which is never made").isEqualTo(race.cancelled());
    }

    /** Sales cancel order {@code orderId}, as from the order screen. */
    private void cancelOrder(UUID orderId) {
        asSales(() -> {
            orders.cancel(orderId, "customer changed their mind");
            return null;
        });
    }

    /** {@link #feeRace} with the carrier not cancelled yet: the cancellation is what the test races. */
    private FeeRace carriedRace() {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        UUID first = confirmedOrder();
        choose(first, a);
        UUID second = confirmedOrder();
        choose(second, a);
        ProductionOrder other = accepted(sent(waived(drawUp(second, 1))));
        carriedBy(kept, first);
        return new FeeRace(kept, first, other);
    }

    @Autowired com.stockflow.order.api.PlateCostsBorne borneCosts;

    /** The set's reason the company bears it after an order, and that order. */
    private Map<String, Object> borneAfter(UUID set) {
        return jdbc.queryForMap("SELECT borne_reason, borne_after_order_id, company_borne FROM ordering.plate_set "
                + "WHERE id = ?", set);
    }

    /** The test SKU's plate verdict for a quote now. */
    private String verdictNow() {
        Map<String, List<com.stockflow.order.internal.domain.PlateFeeRule.SetFacts>> facts =
                plateSetService.feeFacts(List.of(sku.sku()));
        return com.stockflow.order.internal.domain.PlateFeeRule.decide(List.of(sku.sku()), facts, Set.of())
                .get(sku.sku()).reason().name();
    }

    @Test
    @DisplayName("SOAT-CODE-14 M3: an order cancelled after its plates were made, keeping none of its money (no fee to "
            + "the customer), leaves their making to the company - BORNE with its reason and order, in the borne "
            + "report, the plates free for the next order")
    void anOrderCancelledAfterItsPlatesWereMadeKeepingNothingLeavesThemToTheCompany() {
        FeeRace race = carriedRace();
        started(race.other());
        assertThat(plateSet(race.set())).containsEntry("status", "IN_USE");

        cancelOrder(race.cancelled());

        assertThat(feeOrder(race.set())).as("nothing kept of the order's money: no order pays").isNull();
        assertThat(feeState(race.set())).isEqualTo("BORNE");
        assertThat(borneAfter(race.set())).containsEntry("borne_reason", "CARRIER_CANCELLED_AFTER_MADE")
                .containsEntry("borne_after_order_id", race.cancelled()).containsEntry("company_borne", true);
        assertThat(feeChanges(race.set())).endsWith("FEE_RECORDED", "FEE_RELEASED");
        assertThat(plateSetService.releaseFees(race.cancelled())).isZero();
        assertThat(borneCosts.madeBetween(today.minusDays(1), today.plusDays(1)))
                .filteredOn(b -> b.plateSetId().equals(race.set())).singleElement().satisfies(b -> {
                    assertThat(b.kind()).isEqualTo(com.stockflow.order.api.PlateCostsBorne.Kind
                            .CARRIER_CANCELLED_AFTER_MADE);
                    assertThat(b.orderId()).isEqualTo(race.cancelled());
                });
        assertThat(verdictNow()).as("the next order pays nothing for them").isEqualTo("USABLE_SET");
    }

    @Autowired com.stockflow.order.api.QuoteMargins quoteMargins;

    /**
     * A kept set of the test SKU carried by a confirmed order whose own production made it, printing started; the
     * order then cancelled by Sales with an agreed fee of {@code fee} the customer pays. Returns the set and the order.
     */
    private UUID[] madeByItsOwnOrderThenCancelledWithAFee(BigDecimal fee) {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, skuId()));
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder own = accepted(sent(waived(drawUp(orderId, 1))));
        carriedBy(kept, orderId);
        started(own);
        assertThat(plateSet(kept)).containsEntry("status", "IN_USE");
        com.stockflow.support.Await.until("printing started for the order", java.time.Duration.ofSeconds(20),
                () -> Boolean.TRUE.equals(jdbc.queryForObject("SELECT printing_started_at IS NOT NULL FROM "
                        + "ordering.customer_order WHERE id = ?", Boolean.class, orderId)));
        asSales(() -> orders.cancel(orderId, new com.stockflow.order.api.CancelOrderCommand(
                com.stockflow.order.api.CancellationReasonCode.CUSTOMER_REQUEST, null, null, sales.userId(),
                new com.stockflow.order.api.CancellationFee(fee, "Printing ran",
                        "Plates made and the first batch printed", com.stockflow.order.api.CancellationFeeBearer
                        .CUSTOMER))));
        return new UUID[] {kept, orderId};
    }

    private BigDecimal costOf(UUID set) {
        return jdbc.queryForObject("SELECT cost FROM ordering.plate_set WHERE id = ?", BigDecimal.class, set);
    }

    @Test
    @DisplayName("SOAT-CODE-15 P1: an order whose own production made its plates, cancelled with a fee the customer "
            + "pays that covers the plates' cost, stays their carrier - the making ends paid by it, nothing borne")
    void anOrderCancelledWithAFeeCoveringItsPlatesStaysTheirCarrier() {
        BigDecimal cost = new BigDecimal("1500000");
        UUID[] world = madeByItsOwnOrderThenCancelledWithAFee(cost);
        UUID kept = world[0];
        UUID orderId = world[1];
        assertThat(costOf(kept)).isEqualByComparingTo(cost);

        assertThat(feeOrder(kept)).as("the fee kept pays for the making").isEqualTo(orderId);
        assertThat(feeState(kept)).isEqualTo("CARRIED");
        assertThat(borneAfter(kept)).containsEntry("borne_reason", null).containsEntry("company_borne", false);
        assertThat(borneCosts.madeBetween(today.minusDays(1), today.plusDays(1)))
                .noneMatch(b -> b.plateSetId().equals(kept));
    }

    @Test
    @DisplayName("SOAT-CODE-15 P1/P3: cancelled with a fee below the plates' cost - the company bears the difference: "
            + "BORNE for it, dated by the cancellation, in the borne report and the margin report's plate row")
    void anOrderCancelledWithAFeeShortOfItsPlatesLeavesTheDifferenceToTheCompany() {
        UUID[] world = madeByItsOwnOrderThenCancelledWithAFee(new BigDecimal("400000"));
        UUID kept = world[0];
        UUID orderId = world[1];
        BigDecimal difference = costOf(kept).subtract(new BigDecimal("400000"));

        assertThat(feeOrder(kept)).isNull();
        assertThat(feeState(kept)).isEqualTo("BORNE");
        assertThat(borneAfter(kept)).containsEntry("borne_reason", "CARRIER_CANCELLED_AFTER_MADE")
                .containsEntry("borne_after_order_id", orderId);
        assertThat(jdbc.queryForObject("SELECT borne_amount FROM ordering.plate_set WHERE id = ?", BigDecimal.class,
                kept)).isEqualByComparingTo(difference);
        assertThat(borneCosts.madeBetween(today, today)).filteredOn(b -> b.plateSetId().equals(kept)).singleElement()
                .satisfies(b -> {
                    assertThat(b.kind()).isEqualTo(com.stockflow.order.api.PlateCostsBorne.Kind
                            .CARRIER_CANCELLED_AFTER_MADE);
                    assertThat(b.amount()).isEqualByComparingTo(difference);
                    assertThat(b.datedOn()).as("dated by the cancellation").isEqualTo(today);
                    assertThat(b.orderId()).isEqualTo(orderId);
                });
        assertThat(quoteMargins.all(new com.stockflow.order.api.QuoteMargins.Filter(
                com.stockflow.order.api.QuoteMargins.Basis.ORDERS, today, today, null, null, null, null, false), 1000))
                .filteredOn(r -> kept.equals(r.plateSetId())).singleElement().satisfies(r -> {
                    assertThat(r.plateCostBorneByCompany()).isEqualByComparingTo(difference);
                    assertThat(r.orderId()).isEqualTo(orderId);
                });
        assertThat(verdictNow()).as("the next order pays nothing for them").isEqualTo("USABLE_SET");
    }

    @Test
    @DisplayName("SOAT-CODE-13 U1 race: the other order's start first, the carrier's cancellation second - the "
            + "cancellation waits on the plate lock, so the plates are made for the carrier, which keeps their making; "
            + "no deadlock")
    void theStartBeforeTheCarriersCancellation() throws Exception {
        FeeRace race = carriedRace();

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                "plate-set:" + sku.sku(), List.of(() -> started(race.other()),
                        () -> cancelOrder(race.cancelled())));

        assertThat(outcomes).containsOnlyNulls();
        assertThat(plateSet(race.set())).containsEntry("status", "IN_USE");
        assertThat(feeOrder(race.set())).as("made while it carried them, then cancelled keeping nothing (SOAT-CODE-14 "
                + "M3): the company bears them").isNull();
        assertThat(feeState(race.set())).isEqualTo("BORNE");
        assertThat(plateChanges(race.set())).containsExactlyInAnyOrder("CREATED:-", "FEE_RECORDED:-",
                "MADE:" + race.other().id(), "FEE_RELEASED:-");
    }

    @Test
    @DisplayName("SOAT-CODE-13 U1 race: the carrier's cancellation first, the other order's start second - the start "
            + "reads the cancellation under the plate lock and gives the making back before it makes the plates; no "
            + "deadlock")
    void theCarriersCancellationBeforeTheStart() throws Exception {
        FeeRace race = carriedRace();

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                "plate-set:" + sku.sku(), List.of(() -> cancelOrder(race.cancelled()),
                        () -> started(race.other())));

        assertThat(outcomes).containsOnlyNulls();
        assertThat(plateSet(race.set())).containsEntry("status", "IN_USE");
        assertThat(feeOrder(race.set())).as("cancelled before the plates were made: it carries nothing").isNull();
        assertThat(feeState(race.set())).isEqualTo("OWED");
        assertThat(plateChanges(race.set())).containsExactlyInAnyOrder("CREATED:-", "FEE_RECORDED:-",
                "FEE_RELEASED:-", "MADE:" + race.other().id());
    }

    // ---- SOAT-CODE-14 M2: a supplement's application takes its plate locks once, sorted ------------------------------

    @Autowired com.stockflow.order.internal.service.Quotes quotes;
    @Autowired com.stockflow.order.internal.service.QuoteSupplementService supplements;
    @Autowired com.stockflow.order.internal.service.QuoteShippingFeeEstimateService freightBudgets;

    /** A supplement of a quoted order of another SKU, adding the test SKU, sent and waiting for the customer. */
    private record SentSupplement(UUID orderId, UUID quoteId, long version, CurrentUser portal) {
    }

    private SentSupplement supplementAddingTheSku() {
        customerService.addAddress(customerId, sales.userId(), true, new com.stockflow.customer.api.SaveAddressCommand(
                "SHIPPING", "Nguyen Van A", "0901234567", "1 Le Loi", null, "26734", "Ben Nghe", "79", "Ho Chi Minh",
                "VN", null, true, null));
        com.stockflow.support.CustomerSkuRows.Issued other = com.stockflow.support.CustomerSkuRows.issue(jdbc, tx,
                entityManager, customerId, PER_CARTON);
        tx.executeWithoutResult(s -> com.stockflow.support.PlateSetRows.usable(jdbc, other.id()));
        CurrentUser portal = new CurrentUser(customerUser, "portal-" + customerUser, Set.of(Role.CUSTOMER), Set.of(),
                DataScope.ALL, Set.of(), Set.of());
        com.stockflow.support.SendableQuotes sendable = new com.stockflow.support.SendableQuotes(quotes,
                freightBudgets, customerService, jdbc, tx, entityManager);
        List<com.stockflow.order.internal.service.Quotes.Tier> tiers =
                List.of(new com.stockflow.order.internal.service.Quotes.Tier(2, new BigDecimal("3000")));
        com.stockflow.order.internal.service.Quotes.QuoteView draft = quotes.create(sales,
                com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                        new com.stockflow.order.internal.service.Quotes.Draft(Instant.now().plus(
                                java.time.Duration.ofDays(7)), null, List.of(new com.stockflow.order.internal.service
                                .Quotes.Line(other.sku(), 3, tiers)), null, List.of())));
        var sent = sendable.send(sales, draft.id(), quotes.get(sales, draft.id()).version());
        var accepted = quotes.accept(portal, sent.id(), new com.stockflow.order.internal.service.Quotes.Acceptance(
                quotes.get(portal, sent.id()).version(), Map.of()));
        UUID orderId = quotes.convert(sales, accepted.id(), new com.stockflow.order.internal.service.Quotes
                .Conversion(accepted.version(), null, null)).convertedOrder().orderId();
        var opened = supplements.open(sales, accepted.id(), UUID.randomUUID(), null);
        var edited = quotes.edit(sales, opened.id(), opened.version(), new com.stockflow.order.internal.service.Quotes
                .Draft(opened.validUntil(), opened.terms(), List.of(new com.stockflow.order.internal.service.Quotes
                .Line(sku.sku(), 3, tiers, false, null, BigDecimal.ZERO, null, null)), null, List.of(), null, null,
                null, null, com.stockflow.support.DemoData.WAREHOUSE_HCM, List.of()));
        var waiting = sendable.send(sales, edited.id(), quotes.get(sales, edited.id()).version());
        return new SentSupplement(orderId, waiting.id(), quotes.get(portal, waiting.id()).version(), portal);
    }

    private void acceptSupplement(SentSupplement supplement) {
        quotes.accept(supplement.portal(), supplement.quoteId(), new com.stockflow.order.internal.service.Quotes
                .Acceptance(supplement.version(), Map.of()));
    }

    private int linesOf(UUID orderId, String code) {
        return jdbc.queryForObject("SELECT count(*) FROM ordering.order_line WHERE order_id = ? AND sku = ?",
                Integer.class, orderId, code);
    }

    @Test
    @DisplayName("SOAT-CODE-14 M2 race: a supplement adding a SKU applied while a production start makes the SKU's "
            + "plates - the supplement first; both take the plate locks in one sorted order, no deadlock")
    void aSupplementBeforeAProductionStartOverTheSameSku() throws Exception {
        FeeRace race = carriedRace();
        SentSupplement supplement = supplementAddingTheSku();

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                "plate-set:" + sku.sku(), List.of(() -> acceptSupplement(supplement), () -> started(race.other())));

        assertThat(outcomes).containsOnlyNulls();
        assertThat(linesOf(supplement.orderId(), sku.sku())).isEqualTo(1);
        assertThat(plateSet(race.set())).containsEntry("status", "IN_USE");
        assertThat(feeOrder(race.set())).as("still the order that carried it").isEqualTo(race.cancelled());
    }

    @Test
    @DisplayName("SOAT-CODE-14 M2 race: the production start first, the supplement's application second - no deadlock")
    void aProductionStartBeforeASupplementOverTheSameSku() throws Exception {
        FeeRace race = carriedRace();
        SentSupplement supplement = supplementAddingTheSku();

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                "plate-set:" + sku.sku(), List.of(() -> started(race.other()), () -> acceptSupplement(supplement)));

        assertThat(outcomes).containsOnlyNulls();
        assertThat(linesOf(supplement.orderId(), sku.sku())).isEqualTo(1);
        assertThat(plateSet(race.set())).containsEntry("status", "IN_USE");
    }

    // ---- SOAT-CODE-14 U3: an order agreed before the plates expired stands on them while it has a batch to produce --

    /**
     * The test SKU's kept set, made five years ago and kept until yesterday (expired today), whose making a confirmed
     * order - of two batches, or of {@code batches} - agreed three days ago carried; its shipping warehouse chosen.
     */
    private UUID[] expiredUnderAnOrder(int batches) {
        UUID kept = keptSince(today.minusYears(5));
        UUID orderId = batches == 2 ? confirmedOrder() : confirmedOrder(line -> List.of(new SalesContracts.Batch(
                today.plusDays(21), today.plusDays(23), List.of(new SalesContracts.BatchLine(line, CARTONS)))));
        choose(orderId, a);
        carriedBy(kept, orderId);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
                    VALUES (gen_random_uuid(), ?, 'EXTENDED', 'qa', ?, NOW())""", kept, coordinator);
            jdbc.update("UPDATE ordering.plate_set SET extended_until = ? WHERE id = ?", today.minusDays(1), kept);
            jdbc.update("UPDATE ordering.customer_order SET created_at = NOW() - INTERVAL '3 days' WHERE id = ?",
                    orderId);
        });
        return new UUID[] {kept, orderId};
    }

    /** Batch {@code seq} of the order released, as a release from stock records it (its goods produced before). */
    private void released(UUID orderId, int seq) {
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.delivery_batch_release (delivery_batch_id, order_id, seq, warehouse_id,
                                                             released_at, released_by)
                VALUES (?, ?, ?, ?, NOW(), ?)""", batchId(orderId, seq), orderId, seq, a.id(), coordinator));
    }

    private boolean standingInSql(UUID set, UUID orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT ordering.plate_set_expiry_standing(?, NULL, ?)",
                Boolean.class, set, orderId));
    }

    @Test
    @DisplayName("SOAT-CODE-14 U3: plates expired after the order was agreed, its first batch already out - the order "
            + "still has a batch to produce, so the company may bear their remake for it (the order that carried "
            + "the making, too); Java and SQL agree")
    void anOrderWithABatchLeftStandsOnExpiredPlates() {
        UUID[] world = expiredUnderAnOrder(2);
        UUID kept = world[0];
        UUID orderId = world[1];
        released(orderId, 1);

        assertThat(standingInSql(kept, orderId)).isTrue();
        com.stockflow.order.internal.service.PlateSetService.PlateSetView remade = plateSetService.remake(kept,
                plateVersion(kept), com.stockflow.order.internal.domain.PlateSetCause.REMAKE_EXPIRED, new BigDecimal("1200000"), true,
                null, orderId, "agreed before they expired", coordinator);
        assertThat(remade.companyBorne()).isTrue();
        assertThat(remade.borneForOrderId()).isEqualTo(orderId);
    }

    @Test
    @DisplayName("SOAT-CODE-14 U3: every batch of the order out (its one batch released) - nothing left to produce, so "
            + "it does not stand on the expired plates: the customer pays the remake; Java and SQL agree")
    void anOrderWithNoBatchLeftDoesNotStandOnExpiredPlates() {
        UUID[] world = expiredUnderAnOrder(1);
        UUID kept = world[0];
        UUID orderId = world[1];
        released(orderId, 1);

        assertThat(standingInSql(kept, orderId)).isFalse();
        assertThatThrownBy(() -> plateSetService.remake(kept, plateVersion(kept),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_EXPIRED, new BigDecimal("1200000"), true,
                null, orderId, "agreed before they expired", coordinator))
                .satisfies(e -> assertThat(((BusinessException) e).details().toString())
                        .contains("NO_QUOTE_BEFORE_EXPIRY"));
    }

    // ---- D3: a PARTIAL set whose base was retired ----------------------------------------------------------------------

    /** The parent SKU A of the test's customer, the set it prints with (its base), and the test's SKU B's PARTIAL set. */
    private record PartialWorld(com.stockflow.support.CustomerSkuRows.Issued parent, UUID base, UUID partial) {
    }

    /**
     * What the approval leaves for a revision remaking part of its parent's plates: a parent SKU A whose kept set was made
     * at the test's producer a month ago, and the test's SKU B printing with a PARTIAL set on it - B is not on A's set.
     */
    private PartialWorld partialWorld() {
        com.stockflow.support.CustomerSkuRows.Issued parent = com.stockflow.support.CustomerSkuRows.issue(jdbc, tx,
                entityManager, customerId, PER_CARTON);
        UUID base = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, parent.id()));
        tx.executeWithoutResult(s -> com.stockflow.support.PlateSetRows.made(jdbc, base, producer.id(),
                today.minusMonths(1)));
        UUID partial = tx.execute(s -> com.stockflow.support.PlateSetRows.partial(jdbc, skuId(), base));
        return new PartialWorld(parent, base, partial);
    }

    /** B's two production orders: batch 1 sent and accepted while the base was live, batch 2 only drawn up. */
    private record TwoRuns(ProductionOrder first, ProductionOrder second) {
    }

    private TwoRuns twoRuns(UUID partial) {
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        ProductionOrder first = accepted(sent(waived(drawUp(orderId, 1))));
        ProductionOrder second = waived(drawUp(orderId, 2));
        assertThat(List.of(first.lines().get(0).plateSetId(), second.lines().get(0).plateSetId()))
                .containsOnly(partial);
        return new TwoRuns(first, second);
    }

    /** The base a PARTIAL set prints with (SOAT-CODE-9 BLOCKER-2: base_set_id, not based_on_set_id). */
    private UUID baseOf(UUID set) {
        return jdbc.queryForObject("SELECT base_set_id FROM ordering.plate_set WHERE id = ?", UUID.class, set);
    }

    private UUID lineSet(UUID productionOrderId) {
        return jdbc.queryForObject("SELECT plate_set_id FROM ordering.production_order_line WHERE "
                + "production_order_id = ?", UUID.class, productionOrderId);
    }

    private static String plateKey(PartialWorld world, String revisionSku) {
        return "plate-set:" + (world.parent().sku().compareTo(revisionSku) < 0 ? world.parent().sku() : revisionSku);
    }

    @Test
    @DisplayName("SOAT-CODE-2 Unconfirmed, D3: a PARTIAL set prints with its base's other plates, so while that base is "
            + "retired the revision's production order is neither sent nor started")
    void partialPlatesWaitForTheirBase() {
        PartialWorld world = partialWorld();
        TwoRuns runs = twoRuns(world.partial());

        plateSetService.retire(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateRetiredKind.WORN, "Mòn", coordinator);

        assertThatThrownBy(() -> sent(reread(runs.second().id()))).satisfies(e -> {
            assertPlatesRefused(e, world.partial());
            assertThat(((BusinessException) e).details()).containsEntry("basePlateSetId", world.base());
        });
        assertNotSent(runs.second().id());
        assertThatThrownBy(() -> started(runs.first())).satisfies(e -> {
            assertPlatesRefused(e, world.partial());
            assertThat(((BusinessException) e).details()).containsEntry("basePlateSetId", world.base());
        });
        assertThat(reread(runs.first().id()).status()).isEqualTo(ProductionOrderStatus.ACCEPTED);
    }

    @Test
    @DisplayName("D3: the base made again - the PARTIAL set not made yet takes it as its base in the same step; the "
            + "revision is sent and started, and that start makes both")
    void baseRemadeWhilePartialNotMade() {
        PartialWorld world = partialWorld();
        TwoRuns runs = twoRuns(world.partial());
        plateSetService.retire(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateRetiredKind.WORN, "Mòn", coordinator);

        var remade = plateSetService.remake(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("1300000"), false, null, null, null,
                coordinator);

        assertThat(baseOf(world.partial())).isEqualTo(remade.id());
        assertThat(plateChanges(world.partial())).containsExactly("CREATED:-", "BASE_ADOPTED:-");
        assertThat(plateSet(remade.id())).containsEntry("status", "NOT_MADE").containsEntry("cause", "REMAKE_WORN")
                .containsEntry("company_borne", false);
        assertThat(plateSetService.get(world.partial()).base()).satisfies(base -> {
            assertThat(base.setId()).isEqualTo(remade.id());
            assertThat(base.missing()).isFalse();
            assertThat(base.fullSetCauses()).isEmpty();
        });

        ProductionOrder second = sent(reread(runs.second().id()));
        assertThat(second.status()).isEqualTo(ProductionOrderStatus.SENT);
        ProductionOrder first = started(runs.first());
        assertThat(first.status()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
        assertThat(plateSet(remade.id())).containsEntry("status", "IN_USE")
                .containsEntry("holder_producer_id", producer.id());
        assertThat(plateSet(world.partial())).containsEntry("status", "IN_USE");
        assertThat(plateChanges(remade.id())).containsExactly("CREATED:-", "MADE:" + first.id());
        assertThat(plateSetService.get(world.base()).partialSetIds()).as("nothing rests on the retired base")
                .isEmpty();
        assertThat(plateSetService.get(remade.id()).partialSetIds()).containsExactly(world.partial());
    }

    @Test
    @DisplayName("D3: the base made again while the PARTIAL set is in use - it adopts it, and the next run makes the "
            + "remade base")
    void baseRemadeWhilePartialInUse() {
        PartialWorld world = partialWorld();
        tx.executeWithoutResult(s -> com.stockflow.support.PlateSetRows.made(jdbc, world.partial(), producer.id(),
                today.minusDays(5)));
        TwoRuns runs = twoRuns(world.partial());
        plateSetService.retire(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateRetiredKind.OTHER, "Khách đổi màu nền", coordinator);
        var remade = plateSetService.remake(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORKSHOP, new BigDecimal("1300000"), true, null, null,
                "Xưởng làm lại", coordinator);
        assertThat(plateSet(remade.id())).containsEntry("company_borne", true);
        assertThat(baseOf(world.partial())).isEqualTo(remade.id());

        ProductionOrder first = started(runs.first());
        assertThat(first.status()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
        assertThat(plateSet(remade.id())).containsEntry("status", "IN_USE");
        assertThat(plateChanges(world.partial())).containsExactly("CREATED:-", "MADE:-", "BASE_ADOPTED:-");
        assertThat(sent(reread(runs.second().id())).status()).isEqualTo(ProductionOrderStatus.SENT);
    }

    @Test
    @DisplayName("D3: two PARTIAL sets on one base both take the remade base")
    void twoPartialSetsOnOneBase() {
        PartialWorld world = partialWorld();
        com.stockflow.support.CustomerSkuRows.Issued third = com.stockflow.support.CustomerSkuRows.issue(jdbc, tx,
                entityManager, customerId, PER_CARTON);
        UUID otherPartial = tx.execute(s -> com.stockflow.support.PlateSetRows.partial(jdbc, third.id(),
                world.base()));
        assertThat(plateSetService.get(world.base()).partialSetIds())
                .containsExactlyInAnyOrder(world.partial(), otherPartial);
        plateSetService.retire(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP, "Xưởng làm mất",
                coordinator);
        assertThat(plateSetService.get(otherPartial).base()).satisfies(base -> {
            assertThat(base.missing()).isTrue();
            assertThat(base.retiredKind()).isEqualTo(
                    com.stockflow.order.internal.domain.PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP);
            assertThat(base.fullSetCauses()).containsExactly(
                    com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORKSHOP);
        });

        var remade = plateSetService.remake(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORKSHOP, new BigDecimal("1300000"), true, null, null,
                null, coordinator);

        assertThat(List.of(baseOf(world.partial()), baseOf(otherPartial))).containsOnly(remade.id());
        UUID orderId = confirmedOrder();
        choose(orderId, a);
        assertThat(started(accepted(sent(waived(drawUp(orderId, 1))))).status())
                .isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
    }

    @Test
    @DisplayName("D3: a full set for the revision - the PARTIAL set retired REPLACED, the runs not started moved to the "
            + "new set, which is sent and started; not twice, and the parent's base may still be made again")
    void fullSetForTheRevision() {
        PartialWorld world = partialWorld();
        TwoRuns runs = twoRuns(world.partial());
        plateSetService.retire(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateRetiredKind.WORN, "Mòn", coordinator);
        long partialVersion = plateVersion(world.partial());

        var full = plateSetService.fullSet(world.partial(), partialVersion,
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("1800000"),
                "Làm đủ bộ cho mẫu mới", coordinator);

        assertThat(full.cause()).isEqualTo(com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN);
        assertThat(full.companyBorne()).isFalse();
        assertThat(full.basedOnSetId()).isEqualTo(world.partial());
        assertThat(full.originSnapshotId()).isNull();
        assertThat(full.feeOrderId()).isNull();
        assertThat(full.skus()).extracting(com.stockflow.order.internal.service.PlateSetService.SkuView::sku)
                .containsExactly(sku.sku());
        assertThat(jdbc.queryForMap("SELECT status, retired_kind FROM ordering.plate_set WHERE id = ?",
                world.partial())).containsEntry("status", "RETIRED").containsEntry("retired_kind", "REPLACED");
        assertThat(List.of(lineSet(runs.first().id()), lineSet(runs.second().id()))).containsOnly(full.id());

        assertThat(sent(reread(runs.second().id())).status()).isEqualTo(ProductionOrderStatus.SENT);
        ProductionOrder first = started(runs.first());
        assertThat(plateSet(full.id())).containsEntry("status", "IN_USE")
                .containsEntry("holder_producer_id", producer.id());
        assertThat(plateChanges(full.id())).containsExactly("CREATED:-", "MADE:" + first.id());
        assertThat(plateSet(world.base())).as("the retired base untouched").containsEntry("status", "RETIRED");

        assertThatThrownBy(() -> plateSetService.fullSet(world.partial(), plateVersion(world.partial()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("1800000"), null,
                coordinator)).satisfies(e -> {
                    assertThat(code(e)).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID);
                    assertThat(((BusinessException) e).details()).containsEntry("reason", "NOT_PARTIAL");
                });
        var parentRemade = plateSetService.remake(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("1300000"), false, null, null, null,
                coordinator);
        assertThat(parentRemade.partialSetIds()).as("no PARTIAL set left to follow it").isEmpty();
        assertThat(lineSet(runs.second().id())).isEqualTo(full.id());
    }

    /** F7: the world's PARTIAL set made and worn out, then its base worn out and made again; the base remade. */
    private UUID partialWornThenBaseRemade(PartialWorld world) {
        tx.executeWithoutResult(s -> com.stockflow.support.PlateSetRows.made(jdbc, world.partial(), producer.id(),
                today.minusDays(3)));
        plateSetService.retire(world.partial(), plateVersion(world.partial()),
                com.stockflow.order.internal.domain.PlateRetiredKind.WORN, "Mòn", coordinator);
        plateSetService.retire(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateRetiredKind.WORN, "Mòn", coordinator);
        UUID remadeBase = plateSetService.remake(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("1300000"), false, null,
                null, null, coordinator).id();
        assertThat(baseOf(world.partial())).as("a retired set adopts nothing").isEqualTo(world.base());
        return remadeBase;
    }

    @Test
    @DisplayName("SOAT-CODE-12 F7: a PARTIAL set worn out before its base was made again - its remake is born on the "
            + "base in force, with a BASE_ADOPTED row")
    void aRetiredPartialIsRemadeOnTheBaseInForce() {
        PartialWorld world = partialWorld();
        UUID remadeBase = partialWornThenBaseRemade(world);
        UUID remade = plateSetService.remake(world.partial(), plateVersion(world.partial()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("700000"), false, null,
                null, null, coordinator).id();
        assertThat(baseOf(remade)).as("the base in force, not the retired one").isEqualTo(remadeBase);
        assertThat(jdbc.queryForList("SELECT action FROM ordering.plate_set_change WHERE plate_set_id = ? ORDER BY "
                + "changed_at, id", String.class, remade)).contains("CREATED", "BASE_ADOPTED");
    }

    @Test
    @DisplayName("SOAT-CODE-12 F7: the other way out of the same retired PARTIAL set - a full set of its own plates, "
            + "on no base, owed by the customer")
    void aRetiredPartialMayBeReplacedByAFullSet() {
        PartialWorld world = partialWorld();
        partialWornThenBaseRemade(world);
        var full = plateSetService.fullSet(world.partial(), plateVersion(world.partial()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("2000000"), null,
                coordinator);
        assertThat(baseOf(full.id())).as("a full set prints on no base").isNull();
        assertThat(full.feeState()).isEqualTo(com.stockflow.order.internal.domain.PlateFeeState.OWED);
        assertThatThrownBy(() -> plateSetService.remake(world.partial(), plateVersion(world.partial()),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN, new BigDecimal("700000"), false, null,
                null, null, coordinator)).as("one way out only").isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("D3: who pays the full set follows why the base was retired; a live or remade base has no full set")
    void fullSetPayerByBaseRetirement() {
        var worn = com.stockflow.order.internal.domain.PlateRetiredKind.WORN;
        var damaged = com.stockflow.order.internal.domain.PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP;
        var other = com.stockflow.order.internal.domain.PlateRetiredKind.OTHER;
        var customerPays = com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN;
        var companyPays = com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORKSHOP;
        record Case(com.stockflow.order.internal.domain.PlateRetiredKind kind,
                    com.stockflow.order.internal.domain.PlateSetCause refused,
                    com.stockflow.order.internal.domain.PlateSetCause accepted, boolean companyBorne) {
        }
        for (Case c : List.of(new Case(worn, companyPays, customerPays, false),
                new Case(damaged, customerPays, companyPays, true), new Case(other, null, companyPays, true),
                new Case(other, null, customerPays, false))) {
            var parent = com.stockflow.support.CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, PER_CARTON);
            var revision = com.stockflow.support.CustomerSkuRows.issue(jdbc, tx, entityManager, customerId,
                    PER_CARTON);
            UUID base = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, parent.id()));
            tx.executeWithoutResult(s -> com.stockflow.support.PlateSetRows.made(jdbc, base, producer.id(),
                    today.minusMonths(1)));
            UUID partial = tx.execute(s -> com.stockflow.support.PlateSetRows.partial(jdbc, revision.id(), base));
            assertThatThrownBy(() -> plateSetService.fullSet(partial, plateVersion(partial), customerPays,
                    BigDecimal.TEN, null, coordinator)).as("base live")
                    .satisfies(e -> assertThat(((BusinessException) e).details()).containsEntry("reason", "BASE_LIVE"));
            plateSetService.retire(base, plateVersion(base), c.kind(), "Lý do", coordinator);
            if (c.refused() != null) {
                assertThatThrownBy(() -> plateSetService.fullSet(partial, plateVersion(partial), c.refused(),
                        BigDecimal.TEN, null, coordinator)).as(c.kind() + " is not paid as " + c.refused())
                        .satisfies(e -> assertThat(((BusinessException) e).details())
                                .containsEntry("reason", "CAUSE_NOT_FOR_BASE"));
            }
            var full = plateSetService.fullSet(partial, plateVersion(partial), c.accepted(),
                    new BigDecimal("1800000"), null, coordinator);
            assertThat(full.companyBorne()).as(c.toString()).isEqualTo(c.companyBorne());
            assertThat(plateSet(full.id())).containsEntry("cause", c.accepted().name());
        }

        // A base made again leaves no full set to make: its PARTIAL set adopted the remake.
        var parent = com.stockflow.support.CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, PER_CARTON);
        var revision = com.stockflow.support.CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, PER_CARTON);
        UUID base = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, parent.id()));
        tx.executeWithoutResult(s -> com.stockflow.support.PlateSetRows.made(jdbc, base, producer.id(),
                today.minusMonths(1)));
        UUID partial = tx.execute(s -> com.stockflow.support.PlateSetRows.partial(jdbc, revision.id(), base));
        plateSetService.retire(base, plateVersion(base), worn, "Mòn", coordinator);
        plateSetService.remake(base, plateVersion(base), customerPays, new BigDecimal("1300000"), false, null, null, null,
                coordinator);
        assertThatThrownBy(() -> plateSetService.fullSet(partial, plateVersion(partial), customerPays, BigDecimal.TEN,
                null, coordinator)).satisfies(e -> assertThat(((BusinessException) e).details())
                        .containsEntry("reason", "BASE_LIVE"));
        assertThatThrownBy(() -> plateSetService.fullSet(partial, plateVersion(partial),
                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_EXPIRED, BigDecimal.TEN, null, coordinator))
                .extracting(ProductionOrderIntegrationTest::code).isEqualTo(ErrorCode.PLATE_SET_INVALID);
    }

    @Test
    @DisplayName("D3 race: the base made again while the revision's run starts - the start waits for the plate locks, "
            + "then prints with the remade base and makes it; no deadlock")
    void baseRemadeRacingTheRevisionStart() throws Exception {
        PartialWorld world = partialWorld();
        TwoRuns runs = twoRuns(world.partial());
        plateSetService.retire(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateRetiredKind.WORN, "Mòn", coordinator);
        long baseVersion = plateVersion(world.base());
        java.util.concurrent.atomic.AtomicReference<UUID> remade = new java.util.concurrent.atomic.AtomicReference<>();

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                plateKey(world, sku.sku()), List.of(
                        () -> remade.set(plateSetService.remake(world.base(), baseVersion,
                                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN,
                                new BigDecimal("1300000"), false, null, null, null, coordinator).id()),
                        () -> started(runs.first())));

        assertThat(outcomes).containsOnlyNulls();
        assertThat(baseOf(world.partial())).isEqualTo(remade.get());
        assertThat(reread(runs.first().id()).status()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
        assertThat(plateSet(remade.get())).containsEntry("status", "IN_USE");
    }

    @Test
    @DisplayName("D3 race: a full set and a remake of its base at once - one way out wins, the other is refused; no "
            + "deadlock")
    void fullSetRacingTheBaseRemake() throws Exception {
        PartialWorld world = partialWorld();
        plateSetService.retire(world.base(), plateVersion(world.base()),
                com.stockflow.order.internal.domain.PlateRetiredKind.OTHER, "Khác", coordinator);
        long baseVersion = plateVersion(world.base());
        long partialVersion = plateVersion(world.partial());

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                plateKey(world, sku.sku()), List.of(
                        () -> plateSetService.remake(world.base(), baseVersion,
                                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN,
                                new BigDecimal("1300000"), false, null, null, null, coordinator),
                        () -> plateSetService.fullSet(world.partial(), partialVersion,
                                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORKSHOP,
                                new BigDecimal("1800000"), null, coordinator)));

        assertThat(outcomes.get(0)).isNull();
        assertThat(outcomes.get(1)).isInstanceOf(BusinessException.class);
        assertThat(code(outcomes.get(1))).isIn(ErrorCode.OPTIMISTIC_LOCK, ErrorCode.PLATE_SET_STATE_INVALID);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.plate_set WHERE based_on_set_id = ?", Long.class,
                world.partial())).as("no full set").isZero();
        assertThat(plateSet(baseOf(world.partial()))).containsEntry("cause", "REMAKE_WORN");
    }

    private static List<UUID> ids(List<ProductionOrder> productionOrders) {
        return productionOrders.stream().map(ProductionOrder::id).toList();
    }
}
