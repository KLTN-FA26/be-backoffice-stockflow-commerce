package com.stockflow.procurement;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.inventory.internal.service.PutawayService;
import com.stockflow.order.api.CancelOrderCommand;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.ProductionOrderReceiving;
import com.stockflow.order.api.ReceivableProductionOrder;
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
import com.stockflow.order.internal.repository.ProductionOrderTouch;
import com.stockflow.order.internal.service.ProductionScheduleService;
import com.stockflow.order.internal.service.ProductionSampleService;
import com.stockflow.order.internal.service.SalesContracts;
import com.stockflow.order.internal.service.ShippingWarehouseService;
import com.stockflow.procurement.internal.domain.GoodsReceiptStatus;
import com.stockflow.procurement.internal.domain.GoodsReceiptType;
import com.stockflow.procurement.internal.repository.GoodsReceiptTouch;
import com.stockflow.procurement.internal.service.GoodsReceipts;
import com.stockflow.procurement.internal.service.GoodsReceipts.NewLine;
import com.stockflow.procurement.internal.service.GoodsReceipts.NewPackage;
import com.stockflow.procurement.internal.service.GoodsReceipts.PackageView;
import com.stockflow.procurement.internal.service.GoodsReceipts.ReceiptView;
import com.stockflow.support.Await;
import com.stockflow.support.CartonRows;
import com.stockflow.support.ConfirmedDesigns;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.PrintSamples;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.TestPdfs;
import com.stockflow.support.WithCurrentUser;
import com.stockflow.warehouse.api.PutawayTaskView;
import com.stockflow.warehouse.api.PutawayTasks;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 4A-5 against the real database (kltn-docs 03 §4.1, BR-01..BR-15 and edge cases; 17 §4.3 steps 10-11, §5.3): finished
 * goods received against a production order - counted in whole cartons of the line's standard count, in the
 * production order's lot, never more than ordered on all its receipts not cancelled - which moves the production order
 * on; put away, the cartons close the receipt and are held for the confirmed sales order waiting for them.
 *
 * <p>The production orders are real ones: an order of a contract confirmed by its signature (20 cartons of 50,
 * scheduled 12 + 8), its shipping warehouse chosen, a production order drawn up by the coordinator for a batch and
 * approved by the Sales Manager, so SENT - with its print sample waived, or not. Each test issues a customer SKU of its
 * own on a confirmed design (see {@code ProductionOrderIntegrationTest}), so its stock and lots are exact whatever other
 * tests left; the property source and mocks are that test's, so the two share one context.</p>
 *
 * <p>Nothing runs in a test transaction: cartons are checked against their stock rows at commit (V20261020000200),
 * and the registration of a production receipt with its production order is checked at commit too.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class ProductionReceiptIntegrationTest {

    /** Order numbers of this class, apart from those of the other production test classes. */
    private static final AtomicLong ORDER_NUMBERS = new AtomicLong(870_000);

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final int PER_CARTON = 50;
    private static final int CARTONS = 20;
    private static final String LPN = "^LPN-\\d{8}-\\d{6}$";

    /** A warehouse of the test: its code (the prefix of its location codes), its RECEIVING area and one roomy bin. */
    private record Warehouse(UUID id, String code, String receiving, String bin) {
    }

    /** The test's own customer SKU, its item, the carton it is packed in and the catalogue variant that carton is of. */
    private record IssuedSku(String sku, UUID itemId, UUID uomConversionId, UUID variantId) {
    }

    /** Created once per database: more would only grow every list. */
    private static Warehouse a;
    private static Warehouse b;

    @Autowired GoodsReceipts receipts;
    @Autowired ProductionOrderReceiving receiving;
    @Autowired ProductionOrderService productionOrders;
    @Autowired ProductionSampleService samples;
    @Autowired ProductionScheduleService schedule;
    @Autowired ProductionOrderTouch productionOrderTouch;
    @Autowired GoodsReceiptTouch goodsReceiptTouch;
    @Autowired ProducerService producers;
    @Autowired SalesContracts contracts;
    @Autowired OrderService orders;
    @Autowired OrderRepository orderRepository;
    @Autowired ShippingWarehouseService shippingWarehouses;
    @Autowired PutawayService putaway;
    @Autowired PutawayTasks putawayTasks;
    @Autowired FileStorage storage;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate tx;
    @MockitoBean JavaMailSenderImpl mail;

    private CurrentUser sales;
    private UUID coordinator;
    private UUID clerk;
    private UUID customerId;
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
        clerk = tx.execute(s -> ReferenceRows.user(entityManager));
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO customer.customer (id, full_name, email, tax_code, status, version, created_at)
                    VALUES (?, 'Receiving Test Co', ?, ?, 'ACTIVE', 0, NOW())""", customerId,
                    "receiving-" + customerId + "@example.com", "03" + (10_000_000 + ThreadLocalRandom.current()
                            .nextInt(89_999_999)));
            jdbc.update("""
                    INSERT INTO customer.customer_legal_profile (id, customer_id, registered_address,
                        representative_name, representative_title, version, created_at)
                    VALUES (?, ?, '12 Nguyen Hue, TP HCM', 'Le Van D', 'Director', 0, NOW())""",
                    Identifiers.newId(), customerId);
        });
        sku = issueSku();
        producer = producers.register("PR-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT),
                new Producer.Details("Receiving test workshop", null, null, null, Producer.Channel.PDF, 14, null));
        today = LocalDate.now(VIETNAM);
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    private boolean exists(Warehouse warehouse) {
        return jdbc.queryForObject("SELECT count(*) FROM warehouse.warehouse WHERE id = ?", Long.class,
                warehouse.id()) == 1;
    }

    /** An active warehouse with a RECEIVING area and one active, pickable bin that takes putaways. */
    private Warehouse warehouse() {
        UUID id = Identifiers.newId();
        String code = "R" + UUID.randomUUID().toString().replace("-", "").substring(0, 5).toUpperCase(Locale.ROOT);
        String receivingArea = code + "-RCV01";
        String bin = code + "-B01-1-A";
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height,
                                                     version, created_at)
                    VALUES (?, ?, 'ACTIVE', ?, 'Somewhere', 'M', 50, 50, 0, NOW())""", id, "Warehouse " + code, code);
            UUID area = Identifiers.newId();
            jdbc.update("""
                    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code,
                                                            is_pickable, is_putaway_target, status)
                    VALUES (?, ?, 'AREA', ?, FALSE, FALSE, 'ACTIVE')""", area, id, receivingArea);
            jdbc.update("""
                    INSERT INTO warehouse.area (id, warehouse_id, location_id, code, type, name, x, y, width, length,
                                                rotation, is_obstacle, status)
                    VALUES (?, ?, ?, 'RCV01', 'RECEIVING', 'Receiving', 1, 1, 5, 5, 0, FALSE, 'ACTIVE')""",
                    Identifiers.newId(), id, area);
            UUID zone = Identifiers.newId();
            UUID shelf = Identifiers.newId();
            UUID level = Identifiers.newId();
            UUID location = Identifiers.newId();
            jdbc.update("INSERT INTO warehouse.zone (id, warehouse_id, name, color) VALUES (?, ?, 'Zone', '#4F81BD')",
                    zone, id);
            jdbc.update("""
                    INSERT INTO warehouse.shelf (id, warehouse_id, zone_id, code, name, x, y, width, length, rotation,
                                                 is_obstacle, pick_north, pick_east, pick_south, pick_west, status)
                    VALUES (?, ?, ?, 'B01', 'Shelf', 5, 30, 10, 1.2, 0, TRUE, FALSE, FALSE, TRUE, FALSE, 'ACTIVE')""", shelf, id, zone);
            jdbc.update("""
                    INSERT INTO warehouse.shelf_level (id, shelf_id, level_index, elevation, usable_height, max_weight)
                    VALUES (?, ?, 1, 0, 1.4, 5000)""", level, shelf);
            jdbc.update("""
                    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, max_weight, is_pickable,
                                                            is_putaway_target, status)
                    VALUES (?, ?, 'BIN', ?, 5000, TRUE, TRUE, 'ACTIVE')""", location, id, bin);
            jdbc.update("""
                    INSERT INTO warehouse.bin (id, level_id, location_id, code, x, y, width, length, rotation, type)
                    VALUES (?, ?, ?, 'A', 0, 0, 5, 1.2, 0, 'PALLET')""", Identifiers.newId(), level, location);
        });
        return new Warehouse(id, code, receivingArea, bin);
    }

    /**
     * A customer SKU as the design approval leaves it, made to a design the customer really confirmed, packed in its
     * catalogue variant's CARTON of 50 (owner decision Q1, V20270104000100: the carton is the variant's, the customer's
     * SKU has none of its own).
     */
    private IssuedSku issueSku() throws Exception {
        ReferenceRows.ProductRow product = tx.execute(s -> ReferenceRows.publishedProduct(entityManager));
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE product.products SET tax_class = 'STANDARD', kind = 'CUSTOMIZABLE' WHERE id = ?",
                product.productId()));
        ConfirmedDesigns.Design design = ConfirmedDesigns.confirmedFor(storage, jdbc, tx, entityManager, customerId,
                product.productId());
        return tx.execute(s -> {
            UUID id = Identifiers.newId();
            String code = product.sku() + "-R" + id.toString().substring(24, 28).toUpperCase(Locale.ROOT);
            jdbc.update("""
                    INSERT INTO product.customer_skus (id, product_id, variant_id, customer_id, design_snapshot_id, sku,
                        name, status, version, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'Printed cup', 'ACTIVE', 0, NOW())""",
                    id, product.productId(), product.variantId(), customerId, design.snapshotId(), code);
            // Born with its plate set, as the approval writes it (SOAT-THIET-KE #3).
            com.stockflow.support.PlateSetRows.forSku(jdbc, id);
            // The order the production order is for named the SKU, which made its item (owner decision Q5).
            UUID item = CartonRows.item(jdbc, code);
            UUID carton = Identifiers.newId();
            jdbc.update("""
                    INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor,
                        weight_kg, length_cm, width_cm, height_cm, active, version, created_at)
                    VALUES (?, ?, 'CARTON', ?, 1.2, 60, 40, 35, TRUE, 0, NOW())""",
                    carton, product.variantId(), PER_CARTON);
            return new IssuedSku(code, item, carton, product.variantId());
        });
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

    private <T> T asSales(Supplier<T> call) {
        return WithCurrentUser.call(sales, DataScope.ALL, call);
    }

    /**
     * A new order of a contract scheduled 12 cartons three weeks out and the other 8 two weeks later, everything paid
     * before delivery, signed today - so CONFIRMED - shipping from warehouse A, where nothing is held for it.
     */
    private UUID confirmedOrderAtA() {
        UUID orderId = draftOrder();
        UUID line = lineOf(orderId);
        SalesContracts.ContractView drafted = asSales(() -> contracts.create(sales, orderId,
                new SalesContracts.Draft(null, List.of(
                        new SalesContracts.Batch(today.plusDays(21), today.plusDays(23),
                                List.of(new SalesContracts.BatchLine(line, 12))),
                        new SalesContracts.Batch(today.plusDays(35), today.plusDays(37),
                                List.of(new SalesContracts.BatchLine(line, 8)))),
                        List.of(new SalesContracts.Installment("Before delivery", "BEFORE_DELIVERY", null,
                                new BigDecimal("100"), null, null)))));
        SalesContracts.ContractView sent = asSales(() -> contracts.send(sales, orderId, drafted.version()));
        byte[] scan = TestPdfs.blank();
        asSales(() -> contracts.sign(sales, orderId, sent.version(),
                IncomingFiles.sent(List.of(new FileUpload("signed.pdf", "application/pdf", scan.length,
                        new ByteArrayInputStream(scan)))), today));
        assertThat(orders.findById(orderId).orElseThrow().status()).isEqualTo(OrderStatus.CONFIRMED);
        shippingWarehouses.choose(orderId, a.id(), sales.userId());
        return orderId;
    }

    /** Drawn up for {@code batch} and sent by the coordinator: SENT, a print sample to approve first. */
    private ProductionOrder sentWithSample(UUID orderId, int batch) {
        ProductionOrder draft = productionOrders.drawUp(orderId, batch, producer.id(), coordinator);
        assertThat(draft.sampleApprovalRequired()).as("BR-24: a SKU never produced wants a sample").isTrue();
        return productionOrders.send(draft.id(), draft.version(), coordinator);
    }

    /** As {@link #sentWithSample}, the sample waived with a reason: goods can be received while it is SENT. */
    private ProductionOrder sentWithoutSample(UUID orderId, int batch) {
        ProductionOrder draft = productionOrders.drawUp(orderId, batch, producer.id(), coordinator);
        ProductionOrder waived = productionOrders.edit(draft.id(), draft.version(), new ProductionOrder.Draft(
                draft.producerId(), draft.needByDate(), draft.note(), false,
                "The customer approved the same print on paper", null));
        ProductionOrder sent = productionOrders.send(waived.id(), waived.version(), coordinator);
        assertThat(sent.status()).isEqualTo(ProductionOrderStatus.SENT);
        assertThat(sent.sampleApprovalRequired()).isFalse();
        return sent;
    }

    private ReceiptView start(ProductionOrder production) {
        return receipts.createForProductionOrder(new GoodsReceipts.CreateForProductionOrder(production.id(),
                "DN-" + production.code(), null), clerk);
    }

    private static UUID lineId(ProductionOrder production) {
        return production.lines().getFirst().id();
    }

    /** {@code n} new cartons, each holding the standard count. */
    private static List<NewPackage> cartons(int n) {
        List<NewPackage> cartons = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            cartons.add(new NewPackage(null));
        }
        return cartons;
    }

    private ReceiptView count(ReceiptView receipt, UUID productionOrderLine, List<NewPackage> cartons) {
        return receipts.replaceLines(receipt.id(), List.of(NewLine.ofProductionOrderLine(productionOrderLine,
                a.receiving(), cartons)));
    }

    private ProductionOrder reread(UUID id) {
        return productionOrders.detail(id).order();
    }

    private List<HistoryEntry> history(UUID id) {
        return productionOrders.detail(id).history();
    }

    private String registration(UUID receiptId) {
        return jdbc.queryForObject("SELECT status FROM ordering.production_order_receipt WHERE goods_receipt_id = ?",
                String.class, receiptId);
    }

    private String status(UUID receiptId) {
        return jdbc.queryForObject("SELECT status FROM procurement.goods_receipts WHERE id = ?", String.class,
                receiptId);
    }

    private static ErrorCode code(Throwable e) {
        assertThat(e).isInstanceOf(BusinessException.class);
        return ((BusinessException) e).errorCode();
    }

    private static List<String> fields(Throwable thrown) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).fieldErrors().stream().map(e -> e.field() + ":" + e.code()).toList();
    }

    /** The statements in one transaction, the deferred checks run before it ends. */
    private void sqlAtCommit(String statement, Object... args) {
        tx.executeWithoutResult(s -> {
            jdbc.update(statement, args);
            jdbc.execute("SET CONSTRAINTS ALL IMMEDIATE");
        });
    }

    // ---- scenarios --------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("03 §4.1 step 1, BR-01, BR-15: started against a SENT production order with no sample to approve")
    void startedAgainstASentProductionOrder() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);

        ReceiptView receipt = start(production);

        assertThat(receipt.status()).isEqualTo(GoodsReceiptStatus.DRAFT);
        assertThat(receipt.receiptType()).isEqualTo(GoodsReceiptType.PRODUCTION);
        assertThat(receipt.productionOrderId()).isEqualTo(production.id());
        assertThat(receipt.productionOrderCode()).isEqualTo(production.code());
        assertThat(receipt.productionOrderStatus()).isEqualTo("SENT");
        assertThat(receipt.producerId()).isEqualTo(producer.id());
        assertThat(receipt.producerName()).isEqualTo("Receiving test workshop");
        assertThat(receipt.warehouseId()).as("BR-01: at the warehouse it is received at").isEqualTo(a.id());
        assertThat(receipt.number()).matches("GR-\\d{8}-\\d{4,}");
        assertThat(receipt.lines()).isEmpty();
        assertThat(registration(receipt.id())).as("the production order knows of the draft").isEqualTo("DRAFT");
        assertThat(jdbc.queryForMap("SELECT receipt_type, production_order_id "
                + "FROM procurement.goods_receipts WHERE id = ?", receipt.id()))
                .containsEntry("receipt_type", "PRODUCTION").containsEntry("production_order_id", production.id());
        assertThat(reread(production.id()).status()).as("nothing moves before a receipt is confirmed")
                .isEqualTo(ProductionOrderStatus.SENT);

        assertThat(receipts.list(null, null, null, null, null, production.id(), null, 0, 20, null)
                .items()).singleElement().satisfies(row -> {
                    assertThat(row.id()).isEqualTo(receipt.id());
                    assertThat(row.receiptType()).isEqualTo(GoodsReceiptType.PRODUCTION);
                    assertThat(row.productionOrderCode()).isEqualTo(production.code());
                    assertThat(row.producerName()).isEqualTo("Receiving test workshop");
                });
        assertThat(receipts.list(null, a.id(), null, null, null, null, GoodsReceiptType.PRODUCTION, 0,
                100, null).items()).extracting(GoodsReceipts.Row::id).contains(receipt.id());
        assertThat(receipts.list(null, a.id(), null, null, null, null, GoodsReceiptType.PURCHASE, 0, 100,
                null).items()).extracting(GoodsReceipts.Row::id).doesNotContain(receipt.id());
        assertThat(receipts.get(receipt.id()).productionOrderCode()).isEqualTo(production.code());
    }

    @Test
    @DisplayName("BR-15, BR-01: refused while a print sample waits, before it is sent, unknown, or at another warehouse")
    void refusedWhereGoodsCannotBeReceived() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder sample = sentWithSample(orderId, 1);
        assertThatThrownBy(() -> start(sample)).as("SENT with a print sample to approve")
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE))
                .hasMessageContaining("print sample");
        assertThat(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE.httpStatus()).isEqualTo(409);

        ProductionOrder draft = productionOrders.drawUp(orderId, 2, producer.id(), coordinator);
        assertThatThrownBy(() -> start(draft)).as("a DRAFT is not sent yet")
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE))
                .hasMessageContaining("DRAFT");
        assertThatThrownBy(() -> receipts.createForProductionOrder(new GoodsReceipts.CreateForProductionOrder(
                Identifiers.newId(), null, null), clerk)).extracting(ProductionReceiptIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_FOUND);

        // BR-01: the staff of another warehouse do not receive against it.
        UUID otherOrder = confirmedOrderAtA();
        ProductionOrder receivable = sentWithoutSample(otherOrder, 1);
        CurrentUser staffOfB = new CurrentUser(clerk, "clerk-" + clerk, Set.of(Role.WAREHOUSE_STAFF), Set.of(),
                DataScope.WAREHOUSE, Set.of(b.code()), Set.of(b.id()));
        assertThatThrownBy(() -> WithCurrentUser.call(staffOfB, DataScope.WAREHOUSE, () -> start(receivable)))
                .extracting(ProductionReceiptIntegrationTest::code).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
        assertThatThrownBy(() -> WithCurrentUser.call(staffOfB, DataScope.WAREHOUSE, () -> start(sample)))
                .as("another warehouse's staff learn nothing of why it cannot be received")
                .extracting(ProductionReceiptIntegrationTest::code).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
        CurrentUser staffOfA = new CurrentUser(clerk, "clerk-" + clerk, Set.of(Role.WAREHOUSE_STAFF), Set.of(),
                DataScope.WAREHOUSE, Set.of(a.code()), Set.of(a.id()));
        assertThat(WithCurrentUser.call(staffOfA, DataScope.WAREHOUSE, () -> start(receivable)).warehouseId())
                .as("its own warehouse's staff do").isEqualTo(a.id());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM procurement.goods_receipts WHERE production_order_id "
                + "IN (?, ?, ?)", Long.class, sample.id(), draft.id(), receivable.id()))
                .as("only the receipt allowed was started").isEqualTo(1);
    }

    @Test
    @DisplayName("17 BR-24, 03 BR-15 (4A-4): nothing received while the print sample waits; after the customer's "
            + "approval, the receipt starts")
    void receivedOnceTheSampleIsApproved() {
        UUID orderId = confirmedOrderAtA();
        UUID customerUser = PrintSamples.portalUser(jdbc, tx, entityManager, customerId);
        ProductionOrder sent = sentWithSample(orderId, 1);
        ProductionOrder accepted = productionOrders.accept(sent.id(), sent.version(), today.plusDays(10), null, coordinator);
        assertThatThrownBy(() -> start(accepted)).as("ACCEPTED with a print sample to approve")
                .extracting(ProductionReceiptIntegrationTest::code).isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE);

        var opened = samples.open(accepted.id(), null, null, PrintSamples.photos(1), coordinator);
        ProductionOrder pending = reread(accepted.id());
        assertThat(pending.status()).isEqualTo(ProductionOrderStatus.SAMPLE_PENDING);
        assertThatThrownBy(() -> start(pending)).as("SAMPLE_PENDING")
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE))
                .hasMessageContaining("print sample");
        UUID round = opened.rounds().waiting().orElseThrow().id();
        samples.answer(customerId, customerUser, round, com.stockflow.order.internal.domain.SampleRound.Result
                .REPRINT_REQUESTED, "Brighter red");
        assertThatThrownBy(() -> start(reread(accepted.id()))).as("sent back, still pending")
                .extracting(ProductionReceiptIntegrationTest::code).isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE);
        var second = samples.open(accepted.id(), com.stockflow.order.internal.domain.ReprintReason.CUSTOMER_CHANGE,
                null, PrintSamples.photos(1), coordinator);
        samples.answer(customerId, customerUser, second.rounds().waiting().orElseThrow().id(),
                com.stockflow.order.internal.domain.SampleRound.Result.APPROVED, null);

        ProductionOrder printing = reread(accepted.id());
        assertThat(printing.status()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
        ReceiptView receipt = start(printing);
        assertThat(receipt.productionOrderId()).isEqualTo(printing.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM procurement.goods_receipts WHERE production_order_id = ?",
                Long.class, printing.id())).as("only the receipt after the approval").isEqualTo(1);
    }

    @Test
    @DisplayName("03 §4.1 step 2, BR-12, BR-13: counted in labelled cartons of 50; a recount keeps, adds and voids")
    void countedInWholeCartons() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);

        GoodsReceipts.LineView line = count(receipt, lineId(production), cartons(3)).lines().getFirst();

        assertThat(line.productionOrderLineId()).isEqualTo(lineId(production));
        assertThat(line.quantity()).as("3 cartons of 50").isEqualTo(150);
        assertThat(line.lotNumber()).as("BR-03: the production order's code").isEqualTo(production.code());
        assertThat(line.unitOfMeasure()).isEqualTo("CARTON");
        assertThat(line.looseQuantity()).as("BR-12: nothing loose").isZero();
        assertThat(line.packages()).hasSize(3).allSatisfy(p -> {
            assertThat(p.lpn()).matches(LPN);
            assertThat(p.status()).isEqualTo("RECEIVING");
            assertThat(p.quantity()).isEqualTo(PER_CARTON);
            assertThat(p.nominalQty()).isEqualTo(PER_CARTON);
            assertThat(p.locationCode()).isEqualTo(a.receiving());
        });
        assertThat(line.production()).satisfies(p -> {
            assertThat(p.unitsPerCarton()).isEqualTo(PER_CARTON);
            assertThat(p.orderedCartons()).isEqualTo(12);
            assertThat(p.receivedCartons()).isZero();
            assertThat(p.thisReceiptCartons()).isEqualTo(3);
            assertThat(p.remainingCartons()).as("12 - 0 - 3, the draft counted").isEqualTo(9);
            assertThat(p.orderedUnits()).isEqualTo(600);
            assertThat(p.thisReceiptUnits()).isEqualTo(150);
            assertThat(p.remainingUnits()).isEqualTo(450);
        });

        List<PackageView> first = line.packages();
        GoodsReceipts.LineView again = count(receipt, lineId(production), List.of(
                new NewPackage(first.get(0).lpn()), new NewPackage(first.get(1).lpn().toLowerCase(Locale.ROOT)),
                new NewPackage(null))).lines().getFirst();
        assertThat(again.id()).as("the line keeps its id").isEqualTo(line.id());
        assertThat(again.packages()).extracting(PackageView::lpn).hasSize(3)
                .contains(first.get(0).lpn(), first.get(1).lpn()).doesNotContain(first.get(2).lpn());
        assertThat(jdbc.queryForObject("SELECT status FROM inventory.stock_package WHERE lpn = ?", String.class,
                first.get(2).lpn())).as("the carton left out").isEqualTo("VOID");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory.stock_package WHERE goods_receipt_line_id = ?",
                Long.class, line.id())).as("three live, one void").isEqualTo(4);

        // Every refusal of the request at once, each on its field.
        UUID unknown = Identifiers.newId();
        Throwable refused = catchThrowable(() -> receipts.replaceLines(receipt.id(), List.of(
                new NewLine(lineId(production), null, a.receiving(), null, null,
                        List.of(new NewPackage(first.get(0).lpn()), new NewPackage(first.get(0).lpn())), null),
                new NewLine(unknown, "LOT-A", a.bin(), null, null, List.of(), null))));
        assertThat(fields(refused)).containsExactlyInAnyOrder(
                "lines[0].packages[1].lpn:VALIDATION_FAILED",
                "lines[1].lotNumber:LOT_NOT_ALLOWED",
                "lines[1].productionOrderLineId:RECEIPT_LINE_NOT_ON_PRODUCTION_ORDER");
        Throwable noCarton = catchThrowable(() -> receipts.replaceLines(receipt.id(), List.of(
                new NewLine(lineId(production), null, a.bin(), null, "BOX", List.of(), "SOMETHING-ELSE"))));
        assertThat(fields(noCarton)).containsExactlyInAnyOrder("lines[0].packages:VALIDATION_FAILED",
                "lines[0].sku:RECEIPT_LINE_NOT_ON_PRODUCTION_ORDER", "lines[0].locationCode:LOCATION_AREA_MISMATCH",
                "lines[0].unitOfMeasure:UOM_CONVERSION_NOT_FOUND");
        Throwable twice = catchThrowable(() -> receipts.replaceLines(receipt.id(), List.of(
                NewLine.ofProductionOrderLine(lineId(production), a.receiving(), cartons(1)),
                NewLine.ofProductionOrderLine(lineId(production), a.receiving(), cartons(1)))));
        assertThat(fields(twice)).containsExactly("lines[1].productionOrderLineId:DUPLICATE_RECEIPT_LINE");

        assertThat(receipts.get(receipt.id()).lines()).singleElement().satisfies(kept -> {
            assertThat(kept.quantity()).as("a refused count changes nothing").isEqualTo(150);
            assertThat(kept.packages()).hasSize(3);
        });
    }

    @Test
    @DisplayName("Q7, Q10: the company retired the carton the contract was signed in and declared another; the goods of "
            + "that contract are still received in the signed carton")
    void receivedInTheCartonTheContractWasSignedInAfterItWasRetired() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);
        List<PackageView> counted = count(receipt, lineId(production), cartons(2)).lines().getFirst().packages();

        // BR-10, Q8: the company changes carton for every customer of the variant - retire, then declare the new one.
        UUID replacement = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE inventory.uom_conversions SET active = FALSE WHERE id = ?", sku.uomConversionId());
            jdbc.update("""
                    INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor,
                        weight_kg, length_cm, width_cm, height_cm, active, version, created_at)
                    VALUES (?, ?, 'CARTON2', ?, 1.2, 60, 40, 35, TRUE, 0, NOW())""",
                    replacement, sku.variantId(), PER_CARTON);
        });
        assertThat(receiving.find(production.id()).orElseThrow().lines()).singleElement()
                .extracting(ReceivableProductionOrder.Line::uomConversionId)
                .as("the order line's carton, not the variant's carton of today").isEqualTo(sku.uomConversionId());

        GoodsReceipts.LineView recounted = count(receipt, lineId(production), List.of(
                new NewPackage(counted.get(0).lpn()), new NewPackage(counted.get(1).lpn()), new NewPackage(null)))
                .lines().getFirst();
        assertThat(recounted.unitOfMeasure()).as("the carton the contract was signed in").isEqualTo("CARTON");
        assertThat(recounted.units()).as("the one carton the counting screen offers")
                .singleElement().satisfies(unit -> {
                    assertThat(unit.unitOfMeasure()).isEqualTo("CARTON");
                    assertThat(unit.active()).isFalse();
                });
        assertThat(recounted.packages()).hasSize(3)
                .extracting(PackageView::lpn).contains(counted.get(0).lpn(), counted.get(1).lpn());
        assertThat(jdbc.queryForList("""
                SELECT uom_conversion_id FROM inventory.stock_package
                 WHERE goods_receipt_line_id = ? AND status <> 'VOID'""", UUID.class, recounted.id()))
                .as("every carton labelled in the signed carton").hasSize(3).containsOnly(sku.uomConversionId());
        assertThat(jdbc.queryForList("""
                SELECT nominal_qty FROM inventory.stock_package
                 WHERE goods_receipt_line_id = ? AND status <> 'VOID'""", Integer.class, recounted.id()))
                .as("each of the signed count").containsOnly(PER_CARTON);

        // Naming the company's carton of today is naming another carton than the one signed.
        Throwable cartonOfToday = catchThrowable(() -> receipts.replaceLines(receipt.id(), List.of(
                new NewLine(lineId(production), null, a.receiving(), null, "CARTON2", cartons(1), null))));
        assertThat(fields(cartonOfToday)).containsExactly("lines[0].unitOfMeasure:RECEIPT_LINE_UNIT_INVALID");
    }

    @Test
    @DisplayName("Q10: a retired carton that is not the one its order line was signed in takes no goods - the database "
            + "refuses it too")
    void aRetiredCartonNotSignedForTheLineIsRefused() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);
        UUID countedLine = count(receipt, lineId(production), cartons(1)).lines().getFirst().id();
        UUID retiredElsewhere = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor,
                    weight_kg, length_cm, width_cm, height_cm, active, version, created_at)
                VALUES (?, ?, 'OLDBOX', ?, 1.2, 60, 40, 35, FALSE, 0, NOW())""",
                retiredElsewhere, sku.variantId(), PER_CARTON));

        Throwable named = catchThrowable(() -> receipts.replaceLines(receipt.id(), List.of(
                new NewLine(lineId(production), null, a.receiving(), null, "OLDBOX", cartons(1), null))));
        assertThat(fields(named)).containsExactly("lines[0].unitOfMeasure:RECEIPT_LINE_UNIT_INVALID");

        assertThatThrownBy(() -> sqlAtCommit(
                "UPDATE procurement.goods_receipt_lines SET uom_conversion_id = ? WHERE id = ?",
                retiredElsewhere, countedLine))
                .as("check_goods_receipt_line_unit: retired, and not the order line's carton")
                .isInstanceOf(DataAccessException.class).hasMessageContaining("retired");
        assertThat(jdbc.queryForObject("SELECT uom_conversion_id FROM procurement.goods_receipt_lines WHERE id = ?",
                UUID.class, countedLine)).isEqualTo(sku.uomConversionId());
    }

    @Test
    @DisplayName("01 BR-03 (V20261215000100): a carton with no weight is not received, the item having none to stand in; "
            + "once its spec is complete it is")
    void aCartonWithoutItsWeightIsNotReceived() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET weight_kg = NULL WHERE id = ?",
                sku.uomConversionId()));

        Throwable refused = catchThrowable(() -> count(receipt, lineId(production), cartons(2)));
        assertThat(fields(refused)).containsExactly("lines[0].unitOfMeasure:RECEIPT_LINE_UNIT_INVALID");
        assertThat(receipts.get(receipt.id()).lines()).as("nothing counted").isEmpty();

        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET weight_kg = 1.2 WHERE id = ?",
                sku.uomConversionId()));
        assertThat(count(receipt, lineId(production), cartons(2)).lines().getFirst().packages()).hasSize(2);
    }

    @Test
    @DisplayName("BR-02: never more cartons than ordered on all its receipts not cancelled - another draft counts")
    void overReceiptRefusedCountingAnotherDraft() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView first = start(production);
        ReceiptView second = start(production);
        count(first, lineId(production), cartons(8));

        Throwable over = catchThrowable(() -> count(second, lineId(production), cartons(5)));
        assertThat(code(over)).isEqualTo(ErrorCode.RECEIPT_EXCEEDS_PRODUCTION_ORDER);
        assertThat(fields(over)).containsExactly("lines[0].packages:RECEIPT_EXCEEDS_PRODUCTION_ORDER");
        assertThat(((BusinessException) over).fieldErrors()).extracting(FieldError::message).singleElement()
                .asString().contains("orders 12 carton(s) and 8", "4 more at most, not 5");
        assertThat(receipts.get(second.id()).lines()).as("nothing was counted").isEmpty();

        assertThat(count(second, lineId(production), cartons(4)).lines().getFirst()).satisfies(line -> {
            assertThat(line.quantity()).isEqualTo(200);
            assertThat(line.production().receivedCartons()).as("nothing confirmed yet").isZero();
            assertThat(line.production().remainingCartons()).as("12 - 8 on the other draft - 4 here").isZero();
        });
        assertThat(receipts.get(first.id()).lines().getFirst().production().remainingCartons())
                .as("the other draft sees this one's cartons too").isZero();
        assertThat(catchThrowable(() -> count(second, lineId(production), cartons(5))))
                .as("a recount of the same receipt counts its own cartons once")
                .extracting(ProductionReceiptIntegrationTest::code)
                .isEqualTo(ErrorCode.RECEIPT_EXCEEDS_PRODUCTION_ORDER);

        receipts.cancel(first.id());
        assertThat(registration(first.id())).isEqualTo("CANCELLED");
        assertThat(count(second, lineId(production), cartons(12)).lines().getFirst().quantity())
                .as("a cancelled receipt holds nothing").isEqualTo(600);
    }

    @Test
    @DisplayName("03 §4.1 step 6, 17 §4.3 step 11: confirmed into INBOUND cartons in the production order's lot; it moves on")
    void confirmedIntoStockAndTheProductionOrderMovesOn() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);
        count(receipt, lineId(production), cartons(5));

        ReceiptView confirmed = receipts.confirm(receipt.id(), clerk);

        assertThat(confirmed.status()).as("BR-07: no quality check, straight to putaway")
                .isEqualTo(GoodsReceiptStatus.IN_PUTAWAY);
        assertThat(confirmed.confirmedBy()).isEqualTo(clerk);
        assertThat(confirmed.productionOrderStatus()).isEqualTo("PARTIALLY_RECEIVED");
        assertThat(confirmed.lines().getFirst().production()).satisfies(p -> {
            assertThat(p.receivedCartons()).isEqualTo(5);
            assertThat(p.thisReceiptCartons()).isEqualTo(5);
            assertThat(p.remainingCartons()).as("counted in now: 12 - 5").isEqualTo(7);
        });
        assertThat(registration(receipt.id())).isEqualTo("CONFIRMED");
        // INBOUND in its cartons at the receiving area, nothing loose (BR-04, BR-12).
        assertThat(jdbc.queryForList("""
                SELECT p.nominal_qty FROM inventory.stock_package p
                 WHERE p.inventory_item_id = (SELECT id FROM inventory.inventory_items WHERE sku = ?)
                   AND p.status = 'IN_STOCK' AND p.stock_status = 'INBOUND' AND p.location_code = ?""",
                Integer.class, sku.sku(), a.receiving())).hasSize(5).containsOnly(PER_CARTON);
        assertThat(jdbc.queryForList("SELECT DISTINCT status FROM inventory.stock_package WHERE "
                + "goods_receipt_line_id = ? AND status <> 'VOID'", String.class, confirmed.lines().getFirst().id()))
                .containsExactly("IN_STOCK");
        // BR-03: the lot is the production order's, numbered with its code.
        Map<String, Object> lot = jdbc.queryForMap("SELECT * FROM inventory.stock_lot WHERE sku = ?", sku.sku());
        assertThat(lot).containsEntry("origin_type", "PRODUCTION_ORDER").containsEntry("lot_number", production.code())
                .containsEntry("production_order_id", production.id())
                .containsEntry("production_order_code", production.code())
                .doesNotContainKey("goods_receipt_id")   // dropped with the GOODS_RECEIPT origin (V20261214000200)
                .doesNotContainKey("purchase_order_id")   // dropped with purchasing (V20261117000200)
                .containsEntry("warehouse_id", a.id());
        assertThat(jdbc.queryForList("SELECT DISTINCT lot_id FROM inventory.stock_package WHERE status = 'IN_STOCK' "
                + "AND inventory_item_id = (SELECT id FROM inventory.inventory_items WHERE sku = ?)", UUID.class,
                sku.sku())).containsExactly((UUID) lot.get("id"));
        assertThat(jdbc.queryForList("SELECT DISTINCT l.lot_number FROM inventory.stock_package p JOIN "
                + "inventory.stock_lot l ON l.id = p.lot_id WHERE p.status = 'IN_STOCK' AND l.sku = ?",
                String.class, sku.sku())).containsExactly(production.code());

        // BR-15: still SENT, so in production first - when the goods came - then partly received.
        ProductionOrder after = reread(production.id());
        assertThat(after.status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
        assertThat(after.productionStartedAt()).isNotNull();
        assertThat(after.lines().getFirst().receivedCartons()).isEqualTo(5);
        assertThat(history(production.id())).hasSize(4).last().satisfies(h -> {
            assertThat(h.from()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
            assertThat(h.to()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
            assertThat(h.by()).isEqualTo(clerk);
            assertThat(h.reason()).contains(receipt.number());
        });
        assertThat(history(production.id()).get(2)).satisfies(h -> {
            assertThat(h.from()).isEqualTo(ProductionOrderStatus.SENT);
            assertThat(h.to()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
            assertThat(h.by()).isEqualTo(clerk);
            assertThat(h.reason()).contains(receipt.number(), "before mass printing was recorded");
        });

        // Confirming twice, or recording the receipt again, changes nothing.
        assertThatThrownBy(() -> receipts.confirm(receipt.id(), clerk))
                .extracting(ProductionReceiptIntegrationTest::code).isEqualTo(ErrorCode.INVALID_RECEIPT_TRANSITION);
        ReceivableProductionOrder replayed = receiving.recordReceipt(production.id(), receipt.id(),
                Map.of(lineId(production), 5), clerk, Instant.now());
        assertThat(replayed.status()).isEqualTo("PARTIALLY_RECEIVED");
        assertThat(replayed.lines()).singleElement().extracting(ReceivableProductionOrder.Line::receivedCartons)
                .isEqualTo(5);
        assertThat(history(production.id())).hasSize(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory.stock_package WHERE status = 'IN_STOCK' AND "
                + "inventory_item_id = (SELECT id FROM inventory.inventory_items WHERE sku = ?)", Long.class,
                sku.sku())).as("a replay puts no carton into stock twice").isEqualTo(5);

        // A second receipt brings the other 7: the same lot, and the production order is received.
        ReceiptView rest = start(after);
        count(rest, lineId(production), cartons(7));
        assertThat(receipts.confirm(rest.id(), clerk).productionOrderStatus()).isEqualTo("RECEIVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory.stock_lot WHERE sku = ?", Long.class,
                sku.sku())).as("one lot across receipts (BR-03)").isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT DISTINCT lot_id FROM inventory.stock_package WHERE status = 'IN_STOCK' "
                + "AND inventory_item_id = (SELECT id FROM inventory.inventory_items WHERE sku = ?)", UUID.class,
                sku.sku())).containsExactly((UUID) lot.get("id"));
        assertThat(jdbc.queryForObject("SELECT sum(nominal_qty) FROM inventory.stock_package WHERE status = 'IN_STOCK' "
                + "AND inventory_item_id = (SELECT id FROM inventory.inventory_items WHERE sku = ?)", Long.class,
                sku.sku())).isEqualTo(12L * PER_CARTON);
        ProductionOrder received = reread(production.id());
        assertThat(received.status()).isEqualTo(ProductionOrderStatus.RECEIVED);
        assertThat(received.lines().getFirst().receivedCartons()).isEqualTo(12);
        assertThat(history(production.id())).last().satisfies(h -> {
            assertThat(h.from()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
            assertThat(h.to()).isEqualTo(ProductionOrderStatus.RECEIVED);
        });
        assertThatThrownBy(() -> start(received)).as("BR-01: received in full")
                .extracting(ProductionReceiptIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE);
    }

    @Test
    @DisplayName("B2.0: goods received before anyone recorded the start make the production order's plates at its "
            + "producer, in the receipt's transaction")
    void goodsBeforeTheStartMakeThePlates() {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, sku.sku()));
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        assertThat(production.lines().getFirst().plateSetId()).isEqualTo(kept);
        ReceiptView receipt = start(production);
        count(receipt, lineId(production), cartons(5));

        receipts.confirm(receipt.id(), clerk);

        assertThat(reread(production.id()).status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
        assertThat(jdbc.queryForMap("SELECT status, holder_producer_id FROM ordering.plate_set WHERE id = ?", kept))
                .containsEntry("status", "IN_USE").containsEntry("holder_producer_id", producer.id());
        assertThat(jdbc.queryForList("SELECT action || ':' || production_order_id || ':' || changed_by FROM "
                + "ordering.plate_set_change WHERE plate_set_id = ? AND action = 'MADE'", String.class, kept))
                .containsExactly("MADE:" + production.id() + ":" + clerk);
    }

    @Autowired com.stockflow.order.internal.service.PlateSetService plateSetService;
    @Autowired javax.sql.DataSource dataSource;

    @Test
    @DisplayName("SOAT-CODE-2 #3: worn plates made again while goods of their production order are confirmed: one lock "
            + "order on both paths, so both end - the goods are received and printed with the new plates")
    void remakeRacingTheReceiptBothEnd() throws Exception {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, sku.sku()));
        tx.executeWithoutResult(s -> com.stockflow.support.PlateSetRows.made(jdbc, kept, producer.id(),
                today.minusMonths(1)));
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);
        count(receipt, lineId(production), cartons(5));
        long version = jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, kept);
        plateSetService.retire(kept, version, com.stockflow.order.internal.domain.PlateRetiredKind.WORN, "Mòn",
                coordinator);
        long retired = jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, kept);

        List<Throwable> outcomes = com.stockflow.support.AdvisoryLockRace.run(dataSource, jdbc,
                "plate-set:" + sku.sku(), List.of(
                        () -> plateSetService.remake(kept, retired,
                                com.stockflow.order.internal.domain.PlateSetCause.REMAKE_WORN,
                                new BigDecimal("1300000"), false, null, null, null, coordinator),
                        () -> receipts.confirm(receipt.id(), clerk)));

        assertThat(outcomes).as("no deadlock, no failure").containsOnlyNulls();
        UUID remade = jdbc.queryForObject("SELECT plate_set_id FROM ordering.production_order_line WHERE id = ?",
                UUID.class, lineId(production));
        assertThat(remade).isNotEqualTo(kept);
        assertThat(jdbc.queryForMap("SELECT status, holder_producer_id, based_on_set_id FROM ordering.plate_set "
                + "WHERE id = ?", remade)).containsEntry("status", "IN_USE")
                .containsEntry("holder_producer_id", producer.id()).containsEntry("based_on_set_id", kept);
        assertThat(reread(production.id()).status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
    }

    @Test
    @DisplayName("SOAT-CODE-2 #1: goods are not received into production on plates marked worn; the receipt stays a "
            + "draft until the plates are made again")
    void wornPlatesStopGoodsBeforeTheStart() {
        UUID kept = tx.execute(s -> com.stockflow.support.PlateSetRows.notMade(jdbc, sku.sku()));
        tx.executeWithoutResult(s -> com.stockflow.support.PlateSetRows.made(jdbc, kept, producer.id(),
                today.minusMonths(1)));
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);
        count(receipt, lineId(production), cartons(5));
        long version = jdbc.queryForObject("SELECT version FROM ordering.plate_set WHERE id = ?", Long.class, kept);
        plateSetService.retire(kept, version,
                com.stockflow.order.internal.domain.PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP, "Mất", coordinator);

        assertThatThrownBy(() -> receipts.confirm(receipt.id(), clerk))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PLATE_SET_STATE_INVALID));
        assertThat(status(receipt.id())).isEqualTo("DRAFT");
        assertThat(reread(production.id()).status()).isEqualTo(ProductionOrderStatus.SENT);
    }

    @Test
    @DisplayName("03 edge cases: a draft receipt keeps the production order from being cancelled or closed")
    void draftReceiptHoldsTheProductionOrderOpen() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder sent = sentWithoutSample(orderId, 1);
        ReceiptView draft = start(sent);
        ProductionOrder current = reread(sent.id());
        assertThatThrownBy(() -> productionOrders.cancel(current.id(), current.version(), "Customer cancelled",
                coordinator)).satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.PRODUCTION_ORDER_HAS_DRAFT_RECEIPTS))
                .hasMessageContaining(draft.number());
        assertThat(ErrorCode.PRODUCTION_ORDER_HAS_DRAFT_RECEIPTS.httpStatus()).isEqualTo(409);
        receipts.cancel(draft.id());
        assertThat(registration(draft.id())).isEqualTo("CANCELLED");
        assertThat(productionOrders.cancel(current.id(), current.version(), "Customer cancelled", coordinator)
                .status()).as("allowed once the draft is cancelled").isEqualTo(ProductionOrderStatus.CANCELLED);

        // Closed short: a receipt counted in, another one a draft.
        ProductionOrder other = sentWithoutSample(orderId, 1);
        ReceiptView counted = start(other);
        count(counted, lineId(other), cartons(2));
        receipts.confirm(counted.id(), clerk);
        ReceiptView open = start(reread(other.id()));
        ProductionOrder partly = reread(other.id());
        assertThat(partly.status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
        assertThatThrownBy(() -> productionOrders.close(partly.id(), partly.version(), "The producer stops",
                coordinator)).extracting(ProductionReceiptIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_HAS_DRAFT_RECEIPTS);
        receipts.cancel(open.id());
        ProductionOrder closed = productionOrders.close(partly.id(), partly.version(), "The producer stops",
                coordinator);
        assertThat(closed.status()).as("BR-10: closed short by the coordinator only").isEqualTo(
                ProductionOrderStatus.CLOSED);
        assertThat(closed.lines().getFirst().receivedCartons()).isEqualTo(2);
        assertThatThrownBy(() -> start(closed)).extracting(ProductionReceiptIntegrationTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE);
    }

    @Test
    @DisplayName("05, 17 §4.3 step 11: the cartons put away close the receipt and are held for the waiting order")
    void putAwayClosesTheReceiptAndHoldsStockForTheOrder() {
        UUID orderId = confirmedOrderAtA();
        assertThat(shippingWarehouses.coverage(orderId).lines()).singleElement()
                .satisfies(l -> assertThat(l.heldCartons()).isZero());
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);
        count(receipt, lineId(production), cartons(3));
        ReceiptView confirmed = receipts.confirm(receipt.id(), clerk);
        Map<UUID, String> lpns = new java.util.HashMap<>();
        confirmed.lines().getFirst().packages().forEach(p -> lpns.put(p.id(), p.lpn()));

        Await.until("one putaway task per carton", Duration.ofSeconds(20),
                () -> putawayTasks.tasksOfReceipt(receipt.id()).size() == 3);
        List<PutawayTaskView> tasks = putawayTasks.tasksOfReceipt(receipt.id());
        assertThat(tasks).as("a carton each, no loose task (BR-12)").allSatisfy(task -> {
            assertThat(task.stockPackageId()).isNotNull();
            assertThat(task.quantity()).isEqualTo(PER_CARTON);
        });
        for (PutawayTaskView task : tasks) {
            putaway.confirm(task.id(), a.bin(), lpns.get(task.stockPackageId()), clerk);
        }

        Await.until("the receipt to close", Duration.ofSeconds(20), () -> status(receipt.id()).equals("CLOSED"));
        Await.until("the order to hold the cartons put away", Duration.ofSeconds(30),
                () -> shippingWarehouses.coverage(orderId).lines().getFirst().heldCartons() == 3);
        assertThat(jdbc.queryForObject("SELECT sum(nominal_qty) FROM inventory.stock_package WHERE inventory_item_id = "
                + "(SELECT id FROM inventory.inventory_items WHERE sku = ?) AND stock_status = 'AVAILABLE' "
                + "AND location_code = ?", Long.class, sku.sku(), a.bin()))
                .isEqualTo(3L * PER_CARTON);
        assertThat(reread(production.id()).status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
    }

    // ---- WF03: the step just done is first in the next page's list ---------------------------------------------------

    private UUID firstScheduled() {
        return schedule.schedule(producer.id(), null, null, null, false).productionOrders().getFirst().production()
                .productionOrderId();
    }

    private UUID firstListed() {
        return productionOrders.list(null, null, producer.id(), null, false, 0, 20, null).items().getFirst().id();
    }

    private void assertOnTop(ProductionOrder production, String step) {
        assertThat(firstListed()).as("list, after " + step).isEqualTo(production.id());
        assertThat(firstScheduled()).as("schedule, after " + step).isEqualTo(production.id());
    }

    @Test
    @DisplayName("WF03: a draft receipt, a counted receipt (also a second partial one) and a cancelled draft each bring "
            + "the production order first in the list and on the schedule")
    void everyReceiptStepBringsTheProductionOrderToTheTop() {
        ProductionOrder older = sentWithoutSample(confirmedOrderAtA(), 1);
        ProductionOrder newer = sentWithoutSample(confirmedOrderAtA(), 1);
        assertOnTop(newer, "being drawn up last");

        ReceiptView draft = start(older);
        assertOnTop(older, "its draft receipt was opened");

        ReceiptView otherDraft = start(newer);
        assertOnTop(newer, "its draft receipt was opened");

        count(draft, lineId(older), cartons(3));
        receipts.confirm(draft.id(), clerk);
        assertThat(reread(older.id()).status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
        assertOnTop(older, "a first partial receipt was counted in");

        receipts.cancel(otherDraft.id());
        assertOnTop(newer, "its draft receipt was cancelled");

        ReceiptView second = start(reread(older.id()));
        count(second, lineId(older), cartons(2));
        assertThat(receipts.confirm(second.id(), clerk).productionOrderStatus())
                .as("the status does not move: only the lines do").isEqualTo("PARTIALLY_RECEIVED");
        assertOnTop(older, "a second partial receipt was counted in");
        assertThat(reread(older.id()).lines().getFirst().receivedCartons()).isEqualTo(5);
    }

    @Test
    @DisplayName("WF03: one carton put away brings its goods receipt first in the receipts list and its task first among "
            + "the receipt's tasks; the open tasks of a warehouse come changed-last first")
    void aCartonPutAwayBringsItsReceiptAndTaskToTheTop() {
        ProductionOrder first = sentWithoutSample(confirmedOrderAtA(), 1);
        ReceiptView receipt = start(first);
        count(receipt, lineId(first), cartons(3));
        ReceiptView confirmed = receipts.confirm(receipt.id(), clerk);
        Map<UUID, String> lpns = new java.util.HashMap<>();
        confirmed.lines().getFirst().packages().forEach(p -> lpns.put(p.id(), p.lpn()));
        Await.until("one putaway task per carton", Duration.ofSeconds(20),
                () -> putawayTasks.tasksOfReceipt(receipt.id()).size() == 3);

        ProductionOrder second = sentWithoutSample(confirmedOrderAtA(), 1);
        ReceiptView later = start(second);
        assertThat(receipts.list(null, a.id(), null, null, null, null, null, 0, 20, null).items().getFirst().id())
                .as("the receipt opened last is first").isEqualTo(later.id());

        // Not the oldest task: the order the tasks came back in is not the order they were made in.
        PutawayTaskView carton = putawayTasks.tasksOfReceipt(receipt.id()).get(1);
        putaway.confirm(carton.id(), a.bin(), lpns.get(carton.stockPackageId()), clerk);

        assertThat(receipts.list(null, a.id(), null, null, null, null, null, 0, 20, null).items().getFirst().id())
                .as("goods receipt, after a carton of it was put away").isEqualTo(receipt.id());
        assertThat(putaway.list(null, receipt.id(), null, 0, 20).items().getFirst().id())
                .as("putaway task, among the receipt's").isEqualTo(carton.id());
        List<UUID> open = putaway.list(a.id(), null, null, 0, 200).items().stream()
                .map(PutawayService.TaskView::id).toList();
        List<Instant> stamps = open.stream().map(id -> jdbc.queryForObject(
                "SELECT coalesce(last_modified_at, created_at) FROM warehouse.putaway_task WHERE id = ?",
                java.sql.Timestamp.class, id).toInstant()).toList();
        assertThat(stamps).as("open tasks of the warehouse, changed last first").isSortedAccordingTo(
                java.util.Comparator.reverseOrder());
        assertThat(open).doesNotContain(carton.id());
    }

    @Test
    @DisplayName("WF03: stamping a row in a final state never meets a frozen-state rule - a cancelled and a closed "
            + "production order, a cancelled and a closed goods receipt")
    void stampingARowInAFinalStateIsAccepted() {
        ProductionOrder cancelled = sentWithoutSample(confirmedOrderAtA(), 1);
        ReceiptView droppedDraft = start(cancelled);
        receipts.cancel(droppedDraft.id());
        productionOrders.cancel(cancelled.id(), reread(cancelled.id()).version(), "Customer cancelled", coordinator);
        assertThat(reread(cancelled.id()).status()).isEqualTo(ProductionOrderStatus.CANCELLED);
        Instant before = stamp("ordering.production_order", cancelled.id());
        tx.executeWithoutResult(s -> productionOrderTouch.touch(cancelled.id()));
        assertThat(stamp("ordering.production_order", cancelled.id())).isAfter(before);
        assertThat(status(droppedDraft.id())).isEqualTo("CANCELLED");
        Instant receiptBefore = stamp("procurement.goods_receipts", droppedDraft.id());
        tx.executeWithoutResult(s -> goodsReceiptTouch.touch(droppedDraft.id()));
        assertThat(stamp("procurement.goods_receipts", droppedDraft.id())).isAfter(receiptBefore);

        ProductionOrder closed = sentWithoutSample(confirmedOrderAtA(), 1);
        ReceiptView counted = start(closed);
        count(counted, lineId(closed), cartons(2));
        receipts.confirm(counted.id(), clerk);
        ProductionOrder partly = reread(closed.id());
        productionOrders.close(partly.id(), partly.version(), "The producer stops", coordinator);
        assertThat(reread(closed.id()).status()).isEqualTo(ProductionOrderStatus.CLOSED);
        Instant closedBefore = stamp("ordering.production_order", closed.id());
        tx.executeWithoutResult(s -> productionOrderTouch.touch(closed.id()));
        assertThat(stamp("ordering.production_order", closed.id())).isAfter(closedBefore);
    }

    private Instant stamp(String table, UUID id) {
        return jdbc.queryForObject("SELECT coalesce(last_modified_at, created_at) FROM " + table + " WHERE id = ?",
                java.sql.Timestamp.class, id).toInstant();
    }

    @Test
    @DisplayName("17 BR-07: the sales order cancelled while a draft receipt is open - the last draft settled, the "
            + "production order is stopped and the producer told to stop, once")
    void cancelledOrderStopsItsProductionOrderWhenTheLastDraftSettles() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);
        count(receipt, lineId(production), cartons(2));

        asSales(() -> orders.cancel(orderId, new CancelOrderCommand(CancellationReasonCode.CUSTOMER_REQUEST,
                "Customer changed supplier", null, sales.userId())));
        assertThat(reread(production.id()).status().open()).as("a draft receipt keeps it open").isTrue();
        assertThat(stoppedNotices(production.id())).isZero();

        receipts.confirm(receipt.id(), clerk);

        assertThat(reread(production.id()).status()).as("the last draft settled: received from, so closed, not cancelled")
                .isEqualTo(ProductionOrderStatus.CLOSED);
        Await.until("the producer is told to stop", Duration.ofSeconds(20),
                () -> stoppedNotices(production.id()) >= 1);
        assertThat(stoppedNotices(production.id())).as("exactly once").isEqualTo(1);
    }

    @Test
    @DisplayName("17 BR-07: the last draft receipt cancelled with no one to name: the production order of a cancelled "
            + "sales order is left open for the coordinator, and no producer is told yet")
    void cancelledDraftWithNoActorLeavesItToTheCoordinator() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ReceiptView receipt = start(production);
        asSales(() -> orders.cancel(orderId, new CancelOrderCommand(CancellationReasonCode.CUSTOMER_REQUEST,
                "Customer changed supplier", null, sales.userId())));
        assertThat(reread(production.id()).status().open()).as("a draft receipt keeps it open").isTrue();

        // No current user in this context (no security): dropReceipt has no one to name as the one who stopped it.
        receipts.cancel(receipt.id());

        assertThat(status(receipt.id())).isEqualTo("CANCELLED");
        assertThat(reread(production.id()).status()).as("left to the coordinator").isEqualTo(ProductionOrderStatus.SENT);
        assertThat(stoppedNotices(production.id())).isZero();
    }

    @Test
    @DisplayName("17 BR-07: a production order never sent, its sales order cancelled: stopped, and no producer is told")
    void neverSentIsStoppedWithoutTellingTheProducer() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder draft = productionOrders.drawUp(orderId, 1, producer.id(), coordinator);

        asSales(() -> orders.cancel(orderId, new CancelOrderCommand(CancellationReasonCode.CUSTOMER_REQUEST,
                "Customer changed supplier", null, sales.userId())));

        Await.until("the unsent production order is stopped", Duration.ofSeconds(20),
                () -> !reread(draft.id()).status().open());
        assertThat(reread(draft.id()).status()).isEqualTo(ProductionOrderStatus.CANCELLED);
        assertThat(stoppedNotices(draft.id())).as("it was never sent: nothing to stop at the producer").isZero();
    }

    private long stoppedNotices(UUID productionOrderId) {
        return jdbc.queryForObject("""
                SELECT count(DISTINCT serialized_event) FROM event_publication WHERE event_type = ? AND serialized_event LIKE ?""", Long.class,
                com.stockflow.contracts.ProductionOrderStopped.class.getName(), "%" + productionOrderId + "%");
    }

    @Test
    @DisplayName("the database holds the rules too: receivable, its own lines, whole cartons, BR-02, drafts hold it open")
    void databaseHoldsTheRules() {
        UUID orderId = confirmedOrderAtA();
        ProductionOrder production = sentWithoutSample(orderId, 1);
        ProductionOrder draftOrder = productionOrders.drawUp(orderId, 2, producer.id(), coordinator);
        ReceiptView receipt = start(production);
        UUID countedLine = count(receipt, lineId(production), cartons(4)).lines().getFirst().id();
        UUID area = jdbc.queryForObject("SELECT id FROM warehouse.storage_location WHERE location_code = ?",
                UUID.class, a.receiving());

        assertThatThrownBy(() -> sqlAtCommit("""
                INSERT INTO procurement.goods_receipts (id, receipt_number, receipt_type, production_order_id,
                                                        warehouse_id, status, received_at, received_by)
                VALUES (?, ?, 'PRODUCTION', ?, ?, 'DRAFT', NOW(), ?)""", Identifiers.newId(),
                "GR-T-" + ThreadLocalRandom.current().nextInt(1_000_000), draftOrder.id(), a.id(), clerk))
                .as("BR-01: against a production order still a draft").isInstanceOf(DataAccessException.class)
                .hasMessageContaining("goods are not received against it");
        assertThatThrownBy(() -> sqlAtCommit("""
                INSERT INTO procurement.goods_receipt_lines (id, receipt_id, production_order_line_id,
                                                             inventory_item_id, location_id, received_qty, lot_number,
                                                             uom_conversion_id)
                VALUES (?, ?, ?, ?, ?, 100, ?, ?)""", Identifiers.newId(), receipt.id(), lineId(draftOrder),
                sku.itemId(), area, production.code(), sku.uomConversionId()))
                .as("a line of another production order").isInstanceOf(DataAccessException.class)
                .hasMessageContaining("another production order");
        assertThatThrownBy(() -> sqlAtCommit("UPDATE procurement.goods_receipt_lines SET received_qty = 175 "
                + "WHERE id = ?", countedLine)).as("BR-13: not whole cartons").isInstanceOf(DataAccessException.class)
                .hasMessageContaining("not whole cartons");
        assertThatThrownBy(() -> sqlAtCommit("UPDATE procurement.goods_receipt_lines SET received_qty = 650 "
                + "WHERE id = ?", countedLine)).as("BR-02: 13 cartons of the 12 ordered")
                .isInstanceOf(DataAccessException.class).hasMessageContaining("03 BR-02");
        assertThatThrownBy(() -> sqlAtCommit("""
                UPDATE ordering.production_order SET status = 'CANCELLED', cancelled_at = NOW(), cancelled_by = ?,
                       cancellation_reason = 'by hand' WHERE id = ?""", coordinator, production.id()))
                .as("a draft holds it open").isInstanceOf(DataAccessException.class)
                .hasMessageContaining(receipt.number());
        assertThatThrownBy(() -> sqlAtCommit("UPDATE procurement.goods_receipts SET status = 'CANCELLED' "
                + "WHERE id = ?", receipt.id())).as("a receipt cancelled behind its production order's back")
                .isInstanceOf(DataAccessException.class).hasMessageContaining("not registered CANCELLED");

        assertThat(receipts.get(receipt.id()).lines()).singleElement()
                .satisfies(l -> assertThat(l.quantity()).isEqualTo(200));
        assertThat(status(receipt.id())).isEqualTo("DRAFT");
        assertThat(reread(production.id()).status()).isEqualTo(ProductionOrderStatus.SENT);
    }
}
