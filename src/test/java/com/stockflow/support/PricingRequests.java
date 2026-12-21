package com.stockflow.support;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.id.Identifiers;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.PricingDeliveryAddress;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.domain.PricingRequestSource;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Pricing requests a test needs (quote rework 18/12, THIET-KE-BE §4 L0): confirmed, confirmed feasible by the
 * coordinator (owner 20/12) and costed <b>through the domain and the repositories</b> - {@link PricingRequest} and {@link PricingRequestRepository}, the sheets as
 * {@code CostSheet.enterForRequest} makes them - never through the services of lanes L1 ... L3, so every lane can use
 * it from the start and a fixture never builds a world the migrations refuse.
 *
 * <p>Each step runs in its own transaction, as the services' would. {@link #costedForSkus} registers a producer
 * ({@link #producer}): ACTIVE, with an address, declaring no method - so it prints every method - so that every line
 * has one able to print it whatever the demo producers declare ({@code tg_pricing_request_producible}).</p>
 *
 * <pre>
 *   PricingRequests requests = new PricingRequests(pricingRequests, sheets, tx, jdbc, em);
 *   PricingRequest costed = requests.costedForSkus(DemoData.CUSTOMER_ID, sku);
 * </pre>
 */
public final class PricingRequests {

    /**
     * A line to confirm: a SKU, its cartons and their split over the batches (one figure per batch); on a SUPPLEMENT
     * request, the base order's line it changes (null for a line it adds).
     */
    public record Line(String sku, int cartons, List<Integer> batchCartons, UUID amendsOrderLineId) {

        public Line(String sku, int cartons, List<Integer> batchCartons) {
            this(sku, cartons, batchCartons, null);
        }

        /** All {@code cartons} in one batch. */
        public static Line of(String sku, int cartons) {
            return new Line(sku, cartons, List.of(cartons));
        }
    }

    /** Cartons a line of {@link #confirmed(UUID, String...)} asks. */
    public static final int CARTONS = 10;

    private final PricingRequestRepository requests;
    private final SkuCostSheetJpaRepository sheets;
    private final TransactionTemplate tx;
    private final JdbcTemplate jdbc;
    private final EntityManager em;

    public PricingRequests(PricingRequestRepository requests, SkuCostSheetJpaRepository sheets, TransactionTemplate tx,
                           JdbcTemplate jdbc, EntityManager em) {
        this.requests = requests;
        this.sheets = sheets;
        this.tx = tx;
        this.jdbc = jdbc;
        this.em = em;
    }

    /** A delivery address in Ho Chi Minh City, not tied to a book entry. */
    public static PricingDeliveryAddress address() {
        return new PricingDeliveryAddress(null, "Nguyen Van Nhan", "0901234567", "12 Nguyen Hue", null, "26734",
                "Phuong Ben Nghe", "79", "Thanh pho Ho Chi Minh", "VN", null, null);
    }

    /** A REORDER request of {@code customerId}'s {@code skus}, {@value #CARTONS} cartons each, in one batch. */
    public PricingRequest confirmed(UUID customerId, String... skus) {
        return confirmed(customerId, Arrays.stream(skus).map(sku -> Line.of(sku, CARTONS)).toList(), 1, address());
    }

    /**
     * A REORDER request of {@code customerId} for {@code lines} in {@code batches} delivery batches to {@code address},
     * confirmed now by a staff user: AWAITING_ROUTE.
     */
    public PricingRequest confirmed(UUID customerId, List<Line> lines, int batches, PricingDeliveryAddress address) {
        // A reorder is of one design project (the customer's test project), as confirmation resolves it from the SKUs.
        // Written in a transaction of its own: outside one, the pool's connection (auto-commit off) is handed back
        // with the insert uncommitted and Hikari rolls it back, so the request would name a project that is not there.
        UUID project = tx.execute(s -> ReferenceRows.designProject(jdbc, customerId));
        return confirmed(customerId, project, lines, batches, address);
    }

    /** {@link #confirmed(UUID, List, int, PricingDeliveryAddress)} for the design project {@code projectId}. */
    public PricingRequest confirmed(UUID customerId, UUID projectId, List<Line> lines, int batches,
                                    PricingDeliveryAddress address) {
        return confirmed(customerId, projectId, PricingRequestSource.REORDER, null, lines, batches, address, List.of());
    }

    /**
     * {@link #confirmed(UUID, UUID, List, int, PricingDeliveryAddress)} with the delivery date of each batch the
     * customer named, ascending (the first is the requested delivery date, as {@code ck_pricing_request_dates} wants).
     */
    public PricingRequest confirmed(UUID customerId, UUID projectId, List<Line> lines, int batches,
                                    PricingDeliveryAddress address, List<LocalDate> deliveryDates) {
        return confirmed(customerId, projectId, PricingRequestSource.REORDER, null, lines, batches, address,
                deliveryDates);
    }

    /**
     * A SUPPLEMENT request (D16) of the order {@code orderId} of {@code customerId}: {@code lines} add SKUs or change the
     * order lines they name, in {@code batches} batches, delivered to {@code address}; confirmed now: AWAITING_ROUTE.
     */
    public PricingRequest supplementConfirmed(UUID customerId, UUID orderId, List<Line> lines, int batches,
                                              PricingDeliveryAddress address) {
        return confirmed(customerId, null, PricingRequestSource.SUPPLEMENT, orderId, lines, batches, address,
                List.of());
    }

    private PricingRequest confirmed(UUID customerId, UUID projectId, PricingRequestSource source, UUID amendsOrderId,
                                     List<Line> lines, int batches, PricingDeliveryAddress address,
                                     List<LocalDate> deliveryDates) {
        return tx.execute(s -> {
            UUID by = ReferenceRows.user(em);
            List<PricingRequest.LineDraft> drafts = new ArrayList<>();
            for (Line line : lines) {
                Map<String, Object> sku = jdbc.queryForMap("""
                        SELECT c.id AS sku_id, c.design_snapshot_id AS snapshot_id, u.id AS unit_id, u.factor
                          FROM product.customer_skus c
                          JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id AND u.active
                         WHERE c.sku = ?
                         ORDER BY u.factor DESC
                         LIMIT 1""", line.sku());
                drafts.add(new PricingRequest.LineDraft(Identifiers.newId(), (UUID) sku.get("sku_id"), line.sku(),
                        (UUID) sku.get("snapshot_id"), null, (UUID) sku.get("unit_id"),
                        ((Number) sku.get("factor")).intValue(), line.cartons(), line.batchCartons(), line.amendsOrderLineId()));
            }
            PricingRequest.Draft draft = new PricingRequest.Draft(customerId, projectId, source, null,
                    null, null, amendsOrderId, batches, deliveryDates.isEmpty() ? null : deliveryDates.getFirst(),
                    deliveryDates, address, null, drafts, by);
            Instant now = Instant.now();
            String number = PricingRequest.number(BusinessCalendar.date(now), requests.nextNumberSequence());
            PricingRequest request = PricingRequest.create(Identifiers.newId(), number, draft, BusinessHours.standard(),
                    policyHours("route_due_hours"), now);
            return requests.save(request);
        });
    }

    /** A producer that takes work: ACTIVE, with an address, declaring no method (so printing every method). Its id. */
    public UUID producer() {
        UUID id = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO ordering.producer (id, code, name, channel, status, address)
                VALUES (?, ?, 'Xuong in thu', 'PDF', 'ACTIVE', 'KCN Tan Binh, TP HCM')""", id,
                "FX-" + id.toString().substring(24).toUpperCase()));
        return id;
    }

    /**
     * {@code request} confirmed feasible now by a staff user, with no note: AWAITING_COST. The lines no active producer
     * prints are read from the database as the service would ({@code PrintingProducers}).
     */
    public PricingRequest feasible(PricingRequest request) {
        return tx.execute(s -> {
            UUID by = ReferenceRows.user(em);
            PricingRequest locked = requests.findForUpdate(request.id()).orElseThrow();
            locked.confirmFeasibility(null, unprintable(locked), by, BusinessHours.standard(),
                    policyHours("cost_request_due_hours"), Instant.now());
            return requests.save(locked);
        });
    }

    /**
     * {@code request} costed now by a staff user: each SKU at {@code unitCostPerSku}'s unit cost, valid until
     * {@code validUntil}, the sheets written as the Accountant's would be (with their history row): COSTED.
     */
    public PricingRequest costed(PricingRequest request, Map<String, Long> unitCostPerSku, LocalDate validUntil) {
        return tx.execute(s -> {
            UUID by = ReferenceRows.user(em);
            PricingRequest locked = requests.findForUpdate(request.id()).orElseThrow();
            List<PricingRequest.LineCost> costs = locked.lines().stream()
                    .map(l -> new PricingRequest.LineCost(l.id(), BigDecimal.valueOf(unitCostPerSku.get(l.sku()))))
                    .toList();
            Instant now = Instant.now();
            List<CostSheet> written = locked.enterCosts(costs, validUntil, null, Identifiers::newId, by, now);
            PricingRequest saved = requests.save(locked);
            for (CostSheet sheet : written) {
                sheets.save(CostSheetPersistenceMapper.toNewRow(sheet));
            }
            em.flush();
            for (CostSheet sheet : written) {
                jdbc.update("INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, "
                        + "changed_at, created_at) VALUES (?, ?, ?, 'ENTERED', ?, NOW(), NOW())", Identifiers.newId(),
                        sheet.id(), sheet.sku(), by);
            }
            return saved;
        });
    }

    /**
     * One call: a request of {@code customerId}'s {@code skus} ({@value #CARTONS} cartons each, one batch) confirmed
     * feasible (a producer of this fixture prints every method) and costed at {@link CostSheetRows#UNIT_COST} each,
     * valid for a year: COSTED.
     */
    public PricingRequest costedForSkus(UUID customerId, String... skus) {
        PricingRequest confirmed = confirmed(customerId, skus);
        producer();
        Map<String, Long> costs = new LinkedHashMap<>();
        for (String sku : skus) {
            costs.put(sku, CostSheetRows.UNIT_COST);
        }
        return costed(feasible(confirmed), costs, LocalDate.now(BusinessCalendar.ZONE).plusYears(1));
    }

    /** The lines of {@code request} no ACTIVE producer prints (a producer declaring no method prints every one). */
    private List<PricingRequest.Unprintable> unprintable(PricingRequest request) {
        List<PricingRequest.Unprintable> unprintable = new ArrayList<>();
        for (PricingRequestLine line : request.lines()) {
            jdbc.query("""
                    SELECT s.print_method_code FROM design.design_snapshot s
                     WHERE s.id = ? AND s.print_method_code IS NOT NULL
                       AND NOT EXISTS (SELECT 1 FROM ordering.producer p WHERE p.status = 'ACTIVE'
                           AND (NOT EXISTS (SELECT 1 FROM ordering.producer_print_method m WHERE m.producer_id = p.id)
                                OR EXISTS (SELECT 1 FROM ordering.producer_print_method m
                                             JOIN product.print_methods pm ON pm.id = m.print_method_id
                                            WHERE m.producer_id = p.id AND pm.code = s.print_method_code)))""",
                    rs -> {
                        unprintable.add(new PricingRequest.Unprintable(line.id(), rs.getString(1)));
                    }, line.designSnapshotId());
        }
        return unprintable;
    }

    private int policyHours(String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM ordering.pricing_policy", Integer.class);
    }
}
