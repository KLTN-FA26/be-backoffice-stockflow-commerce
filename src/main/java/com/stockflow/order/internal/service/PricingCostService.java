package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.contracts.PricingRequestCosted;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.DesignPrints;
import com.stockflow.design.api.DesignService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.order.internal.domain.CostBands;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.domain.PlateSetStatus;
import com.stockflow.order.internal.entity.SkuCostSheetChangeJpaEntity;
import com.stockflow.order.internal.repository.CostSheetNoticeQueries;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.PricingRequestQueries;
import com.stockflow.order.internal.repository.SkuCostSheetChangeJpaRepository;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintConfigs;
import com.stockflow.product.api.ProductModel;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The Accountant's step (quote rework 18/12, QUYET-DINH step 4; HOP-DONG-API §4): the facts of a request the
 * coordinator confirmed feasible, laid out to cost it outside the system (with a copy as plain text), the entry of one
 * base unit cost per line - freight included, tied to no warehouse (owner 20/12): no freight line anywhere
 * - and the costs read back with the margin bands they give.
 *
 * <p>The facts list fixed information, the same for every customer asking the same (owner 20/12): every ACTIVE
 * warehouse and, per line, those that print its method, with their addresses - for the Accountant to
 * estimate freight; whether they price from the cheapest, an average or a margin of safety is their policy, the system
 * works none of it out. No warehouse is "chosen" for a request.</p>
 *
 * <p>Entering costs takes the request's row lock and writes the request (COSTED) before its sheets, each with an
 * ENTERED history row, in one transaction ({@code tg_sku_cost_sheet_request_line} checks a sheet against its request at
 * commit). Sales never read a cost: the controller holds the reads to {@code sales-cost-sheets:READ} and the facts to
 * {@code production-pricing-routes:READ}.</p>
 */
@Service
public class PricingCostService {

    private static final Logger log = LoggerFactory.getLogger(PricingCostService.class);
    private static final BigDecimal TEN = BigDecimal.TEN;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /** One line's cost as entered. */
    public record LineCost(UUID lineId, BigDecimal unitCost) {
    }

    /** What the Accountant enters (HOP-DONG-API §4.2). */
    public record Enter(long version, LocalDate validUntil, String note, List<LineCost> lines) {
    }

    private final PricingRequestRepository requests;
    private final PricingRequestService requestService;
    private final PricingRequestQueries queries;
    private final PricingRequestReads reads;
    private final SkuCostSheetJpaRepository sheets;
    private final SkuCostSheetChangeJpaRepository sheetChanges;
    private final MarginPolicyReader policies;
    private final CustomerService customers;
    private final WarehouseService warehouses;
    private final DesignPrints prints;
    private final DesignService designs;
    private final PlateSetService plateSets;
    private final PrintConfigs printConfigs;
    private final PrintingWarehouses printing;
    private final CostSheetNoticeQueries sheetNotices;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    /**
     * The facts' optional reads of other modules (a design's files, a product's templates), each in a transaction of its
     * own: one that fails inside the facts' read-only transaction would mark it rollback-only - the catch around it
     * notwithstanding - and the whole answer would end in a 500 at commit instead of a fact left out.
     */
    private final TransactionTemplate apart;

    PricingCostService(PricingRequestRepository requests, PricingRequestService requestService,
                       PricingRequestQueries queries, PricingRequestReads reads, SkuCostSheetJpaRepository sheets,
                       SkuCostSheetChangeJpaRepository sheetChanges, MarginPolicyReader policies,
                       CustomerService customers, WarehouseService warehouses, DesignPrints prints,
                       DesignService designs, PlateSetService plateSets, PrintConfigs printConfigs,
                       PrintingWarehouses printing, CostSheetNoticeQueries sheetNotices,
                       ApplicationEventPublisher events, Clock clock, PlatformTransactionManager transactions) {
        this.apart = new TransactionTemplate(transactions);
        this.apart.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.apart.setReadOnly(true);
        this.requests = requests;
        this.requestService = requestService;
        this.queries = queries;
        this.reads = reads;
        this.sheets = sheets;
        this.sheetChanges = sheetChanges;
        this.policies = policies;
        this.customers = customers;
        this.warehouses = warehouses;
        this.prints = prints;
        this.designs = designs;
        this.plateSets = plateSets;
        this.printConfigs = printConfigs;
        this.printing = printing;
        this.sheetNotices = sheetNotices;
        this.events = events;
        this.clock = clock;
    }

    // ---- the facts (§4.1) -------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PricingRequestViews.CostingFacts facts(CurrentUser user, UUID id) {
        PricingRequest r = requestService.readable(user, id);
        PricingRequestReads.Measures measures = reads.measures(r.lines());
        CustomerLabel label = customers.labels(List.of(r.customerId())).get(r.customerId());
        List<PricingRequestViews.WarehouseRef> activeWarehouses = warehouses.activeWarehouses().stream()
                .sorted(java.util.Comparator.comparing(WarehouseView::name, java.util.Comparator.nullsLast(
                        java.util.Comparator.naturalOrder())))
                .map(PricingRequestReads::warehouseRef).toList();
        Map<UUID, PricingRequestViews.WarehouseRef> refs = new HashMap<>();
        activeWarehouses.forEach(w -> refs.put(w.id(), w));
        Map<UUID, List<com.stockflow.order.internal.domain.WarehouseDirectory.Warehouse>> capable = printing.of(r).byLine();
        Map<UUID, DesignPrint> printOf = prints.ofSnapshots(r.lines().stream()
                .map(PricingRequestLine::designSnapshotId).toList());
        Map<String, String> materials = materials(measures.skus().values());
        List<PricingRequestViews.FactLine> lines = new ArrayList<>();
        BigDecimal volume = BigDecimal.ZERO;
        BigDecimal weight = BigDecimal.ZERO;
        long units = 0;
        for (PricingRequestLine line : r.lines()) {
            DesignPrint print = printOf.get(line.designSnapshotId());
            UomConversion carton = measures.cartons().get(line.uomConversionId());
            BigDecimal each = measures.volumeOf(line);
            BigDecimal lineVolume = PricingRequestReads.scale(PricingRequestReads.multiply(each, line.cartons()));
            BigDecimal lineWeight = PricingRequestReads.scale(PricingRequestReads.multiply(measures.weightOf(line),
                    line.cartons()));
            volume = PricingRequestReads.add(volume, lineVolume);
            weight = PricingRequestReads.add(weight, lineWeight);
            long lineUnits = (long) line.cartons() * line.unitsPerCarton();
            units += lineUnits;
            var sku = measures.skus().get(line.sku());
            lines.add(new PricingRequestViews.FactLine(line.id(), line.lineNo(), line.sku(),
                    sku == null ? null : sku.name(), sku == null ? null : sku.sourceSku(), materials.get(line.sku()),
                    print == null ? null : print.methodCode(), print == null ? null : print.methodName(),
                    print == null ? null : print.layout(), print == null ? null : print.modelKind(),
                    print == null ? null : print.colourCount(),
                    print == null ? List.of() : print.inks().stream().map(i -> new PricingRequestViews.Ink(i.hex(),
                            i.name(), i.ref(), i.white(), i.spot(), i.special())).toList(),
                    print == null ? null : print.plateCount(), plateSet(line.sku(), r.customerId()),
                    capable.getOrDefault(line.id(), List.of()).stream().map(w -> refs.get(w.id()))
                            .filter(java.util.Objects::nonNull).toList(), line.unitsPerCarton(), line.cartons(),
                    lineUnits, carton(carton, each), lineVolume, lineWeight, line.batchCartons(),
                    files(line.designSnapshotId(), r.customerId())));
        }
        PricingRequestViews.Totals totals = new PricingRequestViews.Totals(PricingRequestReads.totalCartons(r), units,
                PricingRequestReads.scale(volume), PricingRequestReads.scale(weight));
        List<PricingRequestViews.Batch> batches = PricingRequestReads.batches(r, measures);
        PricingRequestViews.CustomerRef customer = new PricingRequestViews.CustomerRef(r.customerId(),
                label == null ? null : label.code(), label == null ? null : label.name());
        PricingRequestViews.CostingFacts facts = new PricingRequestViews.CostingFacts(r.id(), r.requestNumber(),
                r.status().name(), r.version(), customer, PricingRequestReads.address(r.address()), r.batchCount(),
                r.requestedDeliveryDate(), r.deliveryDates(), batches, r.feasibilityNote(), r.belowMoqNote(),
                activeWarehouses, lines, totals, null);
        return withCopy(facts);
    }

    /**
     * The material of each SKU's product (kraft, white paper, clear PET...), from the active template of the variant it
     * was drawn on ({@code product :: api PrintConfigs}: the template's model carries it). A SKU whose variant has no
     * active template any more has none here; one read per product.
     */
    private Map<String, String> materials(java.util.Collection<CustomerSku> skus) {
        Map<UUID, List<PrintConfig>> byProduct = new HashMap<>();
        Map<String, String> materials = new HashMap<>();
        for (CustomerSku sku : skus) {
            if (sku.productId() == null || sku.sourceVariantId() == null) {
                continue;
            }
            List<PrintConfig> configs = byProduct.computeIfAbsent(sku.productId(), this::activeTemplates);
            configs.stream().filter(c -> sku.sourceVariantId().equals(c.variantId())).findFirst()
                    .map(c -> materialOf(c.model())).ifPresent(m -> materials.put(sku.sku(), m));
        }
        return materials;
    }

    private List<PrintConfig> activeTemplates(UUID productId) {
        try {
            return apart.execute(status -> printConfigs.activeOfProduct(productId));
        } catch (RuntimeException unavailable) {
            log.debug("Templates of product {} not available: {}", productId, unavailable.getMessage());
            return List.of();
        }
    }

    static String materialOf(ProductModel model) {
        return model == null ? null : model.material();
    }

    private PricingRequestViews.FactPlateSet plateSet(String sku, UUID customerId) {
        return plateSets.list(new PlateSetService.Filter(null, null, null, sku, customerId), 0, 20).items().stream()
                .filter(set -> set.status() != PlateSetStatus.RETIRED).findFirst()
                .map(set -> new PricingRequestViews.FactPlateSet(set.id(), set.status().name(), set.expired(),
                        set.plateReuse(), set.cost(), set.feeState() == null ? null : set.feeState().name(),
                        set.holderWarehouseId() == null ? null
                                : warehouses.findWarehouse(set.holderWarehouseId()).map(PricingRequestReads::warehouseRef)
                                        .orElse(null)))
                .orElse(null);
    }

    private static PricingRequestViews.Carton carton(UomConversion carton, BigDecimal volume) {
        if (carton == null || carton.lengthCm() == null || carton.widthCm() == null || carton.heightCm() == null) {
            return null;
        }
        return new PricingRequestViews.Carton(carton.lengthCm().multiply(TEN), carton.widthCm().multiply(TEN),
                carton.heightCm().multiply(TEN), carton.weightKg(), volume);
    }

    /** Short-lived links to the print-ready file and the technical sheet; null each when the design has none. */
    private PricingRequestViews.Files files(UUID snapshotId, UUID customerId) {
        if (snapshotId == null) {
            return new PricingRequestViews.Files(null, null);
        }
        try {
            List<DesignArtifactRole> roles = apart.execute(status -> designs.confirmedRoles(snapshotId));
            String checksum = apart.execute(status -> designs.verifySnapshot(snapshotId, customerId).checksum());
            return new PricingRequestViews.Files(
                    roles.contains(DesignArtifactRole.PRINT_READY) ? link(snapshotId, checksum,
                            DesignArtifactRole.PRINT_READY) : null,
                    roles.contains(DesignArtifactRole.TECHNICAL_SPEC) ? link(snapshotId, checksum,
                            DesignArtifactRole.TECHNICAL_SPEC) : null);
        } catch (RuntimeException unavailable) {
            log.debug("Design files of snapshot {} not available: {}", snapshotId, unavailable.getMessage());
            return new PricingRequestViews.Files(null, null);
        }
    }

    private String link(UUID snapshotId, String checksum, DesignArtifactRole role) {
        try {
            return apart.execute(status -> designs.fulfillmentDownload(snapshotId, checksum, role)).url();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** The facts as plain text, for the Accountant to paste to a carrier (labels from the vi bundle). */
    static PricingRequestViews.CostingFacts withCopy(PricingRequestViews.CostingFacts f) {
        ResourceBundle t = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        StringBuilder b = new StringBuilder();
        b.append(t.getString("pricing.facts.request").formatted(f.requestNumber())).append('\n');
        if (f.customer() != null) {
            b.append(t.getString("pricing.facts.customer").formatted(nz(f.customer().name()))).append('\n');
        }
        if (f.deliveryAddress() != null) {
            b.append(t.getString("pricing.facts.address").formatted(addressLine(f.deliveryAddress()))).append('\n');
        }
        b.append(t.getString("pricing.facts.batches").formatted(f.batchCount())).append('\n');
        if (f.requestedDeliveryDate() != null) {
            b.append(t.getString("pricing.facts.date").formatted(DAY.format(f.requestedDeliveryDate()))).append('\n');
        }
        List<PricingRequestViews.WarehouseRef> printingAll = printingAll(f);
        if (!printingAll.isEmpty()) {
            b.append(t.getString("pricing.facts.warehouses")).append('\n');
            for (PricingRequestViews.WarehouseRef w : printingAll) {
                b.append("  - ").append(t.getString("pricing.facts.place").formatted(nz(w.name()), nz(w.address())))
                        .append('\n');
            }
        }
        for (PricingRequestViews.FactLine l : f.lines()) {
            b.append(t.getString("pricing.facts.line").formatted(l.lineNo(), l.sku(), nz(l.productName()),
                    l.cartons(), l.unitsPerCarton(), l.totalUnits())).append('\n');
            if (l.printMethodName() != null) {
                b.append("  ").append(t.getString("pricing.facts.print").formatted(l.printMethodName(),
                        l.colourCount() == null ? "-" : l.colourCount().toString(),
                        l.plateCount() == null ? "-" : l.plateCount().toString())).append('\n');
            }
            if (l.carton() != null) {
                b.append("  ").append(t.getString("pricing.facts.carton").formatted(plain(l.carton().lengthMm()),
                        plain(l.carton().widthMm()), plain(l.carton().heightMm()),
                        l.carton().weightKg() == null ? "-" : plain(l.carton().weightKg()))).append('\n');
            }
            if (!l.warehouses().isEmpty()) {
                b.append("  ").append(t.getString("pricing.facts.printedAt")).append('\n');
                for (PricingRequestViews.WarehouseRef p : l.warehouses()) {
                    b.append("    - ").append(t.getString("pricing.facts.place").formatted(nz(p.name()),
                            nz(p.address()))).append('\n');
                }
            }
        }
        PricingRequestViews.Totals s = f.totals();
        b.append(t.getString("pricing.facts.totals").formatted(s.cartons(), s.units(),
                s.volumeM3() == null ? "-" : plain(s.volumeM3()), s.weightKg() == null ? "-" : plain(s.weightKg())));
        if (f.feasibilityNote() != null) {
            b.append('\n').append(t.getString("pricing.facts.note").formatted(f.feasibilityNote()));
        }
        if (f.belowMoqNote() != null) {
            b.append('\n').append(t.getString("pricing.facts.belowMoq").formatted(f.belowMoqNote()));
        }
        return new PricingRequestViews.CostingFacts(f.pricingRequestId(), f.requestNumber(), f.status(), f.version(),
                f.customer(), f.deliveryAddress(), f.batchCount(), f.requestedDeliveryDate(), f.deliveryDates(),
                f.batches(), f.feasibilityNote(), f.belowMoqNote(), f.warehouses(), f.lines(), f.totals(),
                b.toString());
    }

    /**
     * The warehouses printing every line, as the coordinator's confirmation asks: one warehouse prints and ships the
     * whole order (ADR-0023), so a carrier asked to price freight from any other would price a trip that never happens.
     */
    private static List<PricingRequestViews.WarehouseRef> printingAll(PricingRequestViews.CostingFacts f) {
        return f.warehouses().stream()
                .filter(w -> f.lines().stream().allMatch(l -> l.warehouses().contains(w))).toList();
    }

    private static String addressLine(PricingRequestViews.DeliveryAddress a) {
        return String.join(", ", java.util.stream.Stream.of(a.line1(), a.line2(), a.wardName(), a.provinceName())
                .filter(Objects::nonNull).filter(v -> !v.isBlank()).toList());
    }

    private static String nz(String value) {
        return value == null ? "-" : value;
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    // ---- entering costs (§4.2) --------------------------------------------------------------------------------------

    /** The Accountant costs every line: COSTED, the sheets written, Sales told after commit. */
    @Transactional
    public PricingRequestViews.Costs enter(CurrentUser user, UUID id, Enter command) {
        PricingRequest request = requests.findForUpdate(id).orElseThrow(PricingRequestService::notFound);
        PricingRequestService.requireVersion(request, command.version());
        Instant now = clock.instant();
        LocalDate today = BusinessCalendar.date(now);
        LocalDate validUntil = command.validUntil() != null ? command.validUntil()
                : CostSheet.defaultValidUntil(today, policies.company().costValidityDays());
        List<PricingRequest.LineCost> costs = (command.lines() == null ? List.<LineCost>of() : command.lines())
                .stream().map(l -> new PricingRequest.LineCost(l.lineId(), l.unitCost())).toList();
        Supplier<UUID> ids = Identifiers::newId;
        List<CostSheet> entered = request.enterCosts(costs, validUntil, blankToNull(command.note()), ids,
                user.userId(), now);
        requests.save(request);
        for (CostSheet sheet : entered) {
            sheets.saveAndFlush(CostSheetPersistenceMapper.toNewRow(sheet));
            sheetChanges.save(new SkuCostSheetChangeJpaEntity(Identifiers.newId(), sheet.id(), sheet.sku(),
                    CostSheet.Origin.ENTERED.name(), user.userId(), now, sheet.note()));
        }
        // D15: a cost typed again carries no SKU band; the Sales Manager is told which SKUs had one on their last cost.
        List<String> bandsToReview = sheetNotices.skusWithPreviousBand(entered.stream().map(CostSheet::id).toList());
        events.publishEvent(new PricingRequestCosted(request.id(), request.requestNumber(), request.customerId(),
                request.confirmedBy(), null, validUntil, bandsToReview, now));
        log.info("Pricing request {} costed ({} line(s), valid until {})", request.requestNumber(), entered.size(),
                validUntil);
        return costs(user, id);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    // ---- the costs read back (§4.3) ---------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PricingRequestViews.Costs costs(CurrentUser user, UUID id) {
        PricingRequest r = requestService.readable(user, id);
        List<CostSheet> all = sheets.findAllOfRequest(r.id()).stream().map(CostSheetPersistenceMapper::toDomain)
                .toList();
        List<CostSheet> inForce = all.stream().filter(s -> s.status() == CostSheet.Status.ACTIVE).toList();
        LocalDate today = BusinessCalendar.date(clock.instant());
        List<String> skus = r.lines().stream().map(PricingRequestLine::sku).toList();
        CostBands bands = inForce.isEmpty() ? null
                : policies.bandsOfSheets(inForce, policies.types(skus), today);
        Map<UUID, String> names = reads.names(inForce.stream().map(CostSheet::enteredBy).filter(Objects::nonNull)
                .toList());
        Map<String, List<CostSheet>> bySku = new HashMap<>();
        all.forEach(s -> bySku.computeIfAbsent(s.sku(), k -> new ArrayList<>()).add(s));
        List<PricingRequestViews.CostLine> lines = new ArrayList<>();
        for (PricingRequestLine line : r.lines()) {
            CostSheet sheet = inForce.stream().filter(s -> s.sku().equals(line.sku())).findFirst().orElse(null);
            if (sheet == null) {
                continue;
            }
            var band = bands == null ? null : bands.read(line.sku(), line.cartons()).band();
            lines.add(new PricingRequestViews.CostLine(line.id(), line.sku(), sheet.id(),
                    sheet.breaks().getFirst().unitCost(), sheet.validFrom(), sheet.validUntil(),
                    sheet.origin().name(), sheet.enteredBy() == null ? null
                    : PricingRequestReads.user(sheet.enteredBy(), names), sheet.enteredAt(),
                    band == null ? null : band.suggestedUnitPrice(), band == null ? null : band.floorUnitPrice(),
                    bySku.getOrDefault(line.sku(), List.of()).stream()
                            .map(s -> new PricingRequestViews.CostHistory(s.id(), s.breaks().getFirst().unitCost(),
                                    s.origin().name(), s.validUntil(), s.status().name())).toList()));
        }
        PricingRequestViews.RequestRef reusedFrom = r.costsReusedFromId() == null ? null
                : new PricingRequestViews.RequestRef(r.costsReusedFromId(),
                queries.requestNumbers(List.of(r.costsReusedFromId())).get(r.costsReusedFromId()));
        return new PricingRequestViews.Costs(r.id(), r.status().name(), r.version(), lines, reusedFrom);
    }
}
