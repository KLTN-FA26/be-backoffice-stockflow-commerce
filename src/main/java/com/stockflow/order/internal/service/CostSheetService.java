package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Specs;
import com.stockflow.contracts.CostSheetPublished;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.CostBands;
import com.stockflow.order.internal.domain.CostBreak;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.MarginLayer;
import com.stockflow.order.internal.domain.MarginPair;
import com.stockflow.order.internal.domain.MarginPolicy;
import com.stockflow.order.internal.domain.PriceBand;
import com.stockflow.order.internal.domain.SkuMarginBand;
import com.stockflow.order.internal.entity.MarginPolicyChangeJpaEntity;
import com.stockflow.order.internal.entity.SkuCostSheetChangeJpaEntity;
import com.stockflow.order.internal.entity.SkuCostSheetJpaEntity;
import com.stockflow.order.internal.entity.SkuMarginOverrideJpaEntity;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.CostSheetSpecs;
import com.stockflow.order.internal.repository.MarginPolicyChangeJpaRepository;
import com.stockflow.order.internal.repository.SkuCostSheetChangeJpaRepository;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.order.internal.repository.SkuMarginOverrideJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.PrintProductTypeSummary;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The cost sheets (ADR-0021; KE-HOACH 3.2, 3.4; THIET-KE k.1): the Accountant enters a SKU's cost by carton break and
 * its validity; the sheet in force is superseded by the new one; every reader sees each break's price band worked out
 * now, from the cost and the margin policy in force ({@link MarginPolicyReader}), never stored.
 *
 * <p>Lock order of a save (KE-HOACH 5.2): {@code cost-sheet:<sku>} advisory lock, then the SKU's sheet in force
 * {@code FOR UPDATE}. The list, the detail and a SKU's sheets read a fixed number of statements whatever their size.</p>
 */
@Service
public class CostSheetService {

    /** What the Accountant typed (THIET-KE k.1 {@code POST /cost-sheets}). */
    public record EnterCostSheetCommand(String sku, LocalDate validFrom, LocalDate validUntil, List<CostBreak> breaks,
                                        UUID sourceSheetId, String note) {
    }

    /** The list's filters; null: no filter. */
    public record CostSheetFilter(UUID customerId, String sku, UUID printProductTypeId, State state,
                                  Integer expiringWithinDays, Boolean hasOwnBand, MarginLayer layer) {
    }

    /** Whether a sheet prices quotes today: in force and not past its last day, past it, or replaced. */
    public enum State { VALID, EXPIRED, SUPERSEDED }

    /** A break's band as the cost sheet screen shows it; the two margins are read beside the markups typed (P10). */
    public record BandView(BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent, BigDecimal floorUnitPrice,
                           BigDecimal suggestedUnitPrice, BigDecimal floorMarginOnPrice,
                           BigDecimal suggestedMarginOnPrice, MarginLayer layer) {

        static BandView of(PriceBand band) {
            return new BandView(band.pair().minPercent(), band.pair().targetPercent(), band.floorUnitPrice(),
                    band.suggestedUnitPrice(), band.floorMarginOnPricePercent(), band.suggestedMarginOnPricePercent(),
                    band.layer());
        }
    }

    public record BreakView(int minCartons, BigDecimal unitCost, BandView band) {
    }

    public record BreakPairView(int minCartons, BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent) {
    }

    /** The sheet's SKU band (layer c), if it has one. */
    public record OverrideView(UUID id, BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent,
                               List<BreakPairView> breaks, String reason, UUID setBy, String setByName, Instant setAt,
                               UUID keptFromOverrideId, UUID fromPriceReviewId, long version) {
    }

    public record SourceSheetView(UUID id, String sku) {
    }

    /**
     * One line of a sheet's history: {@code COST} - what happened to the sheet ({@code action} ENTERED, EXTENDED,
     * COPIED_FROM_PARENT, SUPERSEDED); {@code BAND} - a change of its SKU band ({@code action} SET or REMOVED, the
     * pairs before and after, per break when {@code minCartons} is set).
     */
    public record HistoryEntry(String kind, String action, Integer minCartons, BigDecimal minBefore,
                               BigDecimal targetBefore, BigDecimal minAfter, BigDecimal targetAfter, UUID by,
                               String byName, Instant at, String note) {
    }

    /**
     * A cost sheet as the screens show it (THIET-KE k.1). {@code productType} is the SKU's print product type, null
     * when its variant has none; {@code history} is filled by the detail only.
     */
    public record SheetView(UUID id, String sku, UUID customerSkuId, UUID customerId, String customerName,
                            PrintProductTypeSummary productType, CostSheet.Status status, State state,
                            CostSheet.Origin origin, SourceSheetView sourceSheet, LocalDate validFrom,
                            LocalDate validUntil, List<BreakView> breaks, OverrideView override, UUID enteredBy,
                            String enteredByName, Instant enteredAt, String note, long version,
                            List<HistoryEntry> history) {
    }

    /** The advisory lock every write of a SKU's sheets is made under (KE-HOACH 5.2); CostRequestService's too. */
    static final String LOCK = CostRequestService.LOCK;

    private final SkuCostSheetJpaRepository sheets;
    private final SkuCostSheetChangeJpaRepository sheetChanges;
    private final SkuMarginOverrideJpaRepository bands;
    private final MarginPolicyChangeJpaRepository policyChanges;
    private final MarginPolicyReader reader;
    private final CustomerSkus customerSkus;
    private final CustomerService customers;
    private final IdentityService identity;
    private final CostRequestService costRequests;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    CostSheetService(SkuCostSheetJpaRepository sheets, SkuCostSheetChangeJpaRepository sheetChanges,
                     SkuMarginOverrideJpaRepository bands, MarginPolicyChangeJpaRepository policyChanges,
                     MarginPolicyReader reader, CustomerSkus customerSkus, CustomerService customers,
                     IdentityService identity, CostRequestService costRequests, ApplicationEventPublisher events,
                     Clock clock) {
        this.sheets = sheets;
        this.sheetChanges = sheetChanges;
        this.bands = bands;
        this.policyChanges = policyChanges;
        this.reader = reader;
        this.customerSkus = customerSkus;
        this.customers = customers;
        this.identity = identity;
        this.costRequests = costRequests;
        this.events = events;
        this.clock = clock;
    }

    /**
     * A new sheet for a customer SKU, in force from its save; the sheet in force before it is superseded. Without a
     * first day it starts today; without a last day it ends {@code cost_validity_days} after its first. The SKU's open
     * pricing request is fulfilled by it in the same transaction when it prices every carton count asked (BR-Q21), and
     * {@code CostSheetPublished} names it.
     *
     * @throws BusinessException {@code CUSTOMER_SKU_NOT_FOUND}; {@code COST_SHEET_SKU_INACTIVE} for a SKU not ACTIVE;
     *         {@code COST_SHEET_NOT_FOUND} for a source sheet that does not exist; {@code COST_SHEET_BREAKS_INVALID},
     *         {@code COST_SHEET_VALIDITY_INVALID} (see {@link CostSheet#enter})
     */
    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "cost-sheet", resourceId = "#result?.id()")
    public SheetView enter(EnterCostSheetCommand command, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        String code = command.sku() == null ? "" : command.sku().strip();
        CustomerSku sku = customerSkus.find(code).orElseThrow(() -> new BusinessException(
                ErrorCode.CUSTOMER_SKU_NOT_FOUND, "Customer SKU " + code + " not found"));
        if (!"ACTIVE".equals(sku.status())) {
            throw new BusinessException(ErrorCode.COST_SHEET_SKU_INACTIVE,
                    "Customer SKU " + sku.sku() + " is " + sku.status());
        }
        if (command.sourceSheetId() != null && !sheets.existsById(command.sourceSheetId())) {
            throw new BusinessException(ErrorCode.COST_SHEET_NOT_FOUND,
                    "Source cost sheet " + command.sourceSheetId() + " not found");
        }
        Instant now = clock.instant();
        LocalDate validFrom = command.validFrom() != null ? command.validFrom() : BusinessCalendar.date(now);
        LocalDate validUntil = command.validUntil() != null ? command.validUntil()
                : CostSheet.defaultValidUntil(validFrom, reader.company().costValidityDays());
        CostSheet sheet = CostSheet.enter(Identifiers.newId(), new CostSheet.Entry(sku.id(), sku.sku(),
                sku.ownerCustomerId(), validFrom, validUntil, command.breaks(), command.sourceSheetId(),
                command.note(), actor, now));

        sheets.lockKey(LOCK + sku.sku());
        return views(List.of(save(sheet, actor, null, now)), false).get(0);
    }

    /**
     * "Gia hạn giá vốn" (KE-HOACH 3.2c T1b; BR-Q36): a new sheet of the same SKU with exactly the breaks and costs of
     * sheet {@code id}, in force from today to the later of its own last day and today plus {@code cost_validity_days},
     * origin EXTENDED, its source the old sheet, entered by whoever clicked; the old sheet is superseded. An extension
     * never shortens (SOAT-CODE-5 F1): when today plus the default is no later than the old last day there is nothing to
     * extend, and it is refused rather than superseding a sheet with its twin. A sheet already expired may be extended. The
     * SKU band of the old sheet goes with it - the same figures, so the band set on them still holds - as a band that
     * keeps the old one ({@code kept_from_override_id}), logged in the band history as moved by whoever clicked. The
     * SKU's open pricing request is fulfilled by it as by any save.
     *
     * <p>Locks: {@code cost-sheet:<sku>}, then the old sheet {@code FOR UPDATE} - the order of {@link #enter}, so an
     * extension and an entry of the same SKU queue and the later one supersedes the earlier one's sheet, or finds the
     * sheet it extends replaced.</p>
     *
     * @throws BusinessException {@code COST_SHEET_NOT_FOUND}; {@code COST_SHEET_SUPERSEDED} when a newer sheet
     *         replaced it (its id in {@code details.activeSheetId}); {@code OPTIMISTIC_LOCK} for a version that is not
     *         the sheet's; {@code COST_SHEET_SKU_INACTIVE} for a SKU no longer ACTIVE;
     *         {@code COST_SHEET_EXTENSION_NOT_LATER} when the sheet already runs as long as an extension would
     */
    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "cost-sheet", resourceId = "#result?.id()")
    public SheetView extend(UUID id, long version, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        String code = sheets.findSkuOf(id).orElseThrow(() -> new BusinessException(ErrorCode.COST_SHEET_NOT_FOUND,
                "Cost sheet " + id + " not found"));
        // The lock before the first read of the row: a row read earlier would stay in the persistence context, and a
        // FOR UPDATE that returns a managed instance does not refresh it.
        sheets.lockKey(LOCK + code);
        SkuCostSheetJpaEntity row = sheets.findByIdForUpdate(id).orElseThrow(() -> new BusinessException(
                ErrorCode.COST_SHEET_NOT_FOUND, "Cost sheet " + id + " not found"));
        CostSheet old = sheets.findWithBreaks(List.of(id)).stream().findFirst()
                .map(CostSheetPersistenceMapper::toDomain).orElseThrow();
        if (old.status() == CostSheet.Status.ACTIVE && row.getVersion() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Cost sheet " + id + " changed since it was read");
        }
        CustomerSku sku = customerSkus.find(code).orElseThrow(() -> new BusinessException(
                ErrorCode.CUSTOMER_SKU_NOT_FOUND, "Customer SKU " + code + " not found"));
        if (!"ACTIVE".equals(sku.status())) {
            throw new BusinessException(ErrorCode.COST_SHEET_SKU_INACTIVE,
                    "Customer SKU " + sku.sku() + " is " + sku.status());
        }
        Instant now = clock.instant();
        LocalDate today = BusinessCalendar.date(now);
        LocalDate proposed = CostSheet.defaultValidUntil(today, reader.company().costValidityDays());
        // The later of the two: never shorter than the sheet it replaces; the same day is refused by the aggregate.
        LocalDate validUntil = proposed.isAfter(old.validUntil()) ? proposed : old.validUntil();
        CostSheet extended = old.extend(Identifiers.newId(), today, validUntil, actor, now);
        return views(List.of(save(extended, actor, null, now)), false).get(0);
    }

    /**
     * Saves a sheet a revision's approval copied from its parent SKU's (KE-HOACH 3.2c T2; {@link ParentCostSheetCopier}),
     * in the approval's transaction, which already holds {@code cost-sheet:<sku>} of both SKUs. Nobody typed it: its
     * history row names nobody and {@code CostSheetPublished} names the parent SKU, so the Accountant is told.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public CostSheet saveCopy(CostSheet copy, String parentSku) {
        if (copy.origin() != CostSheet.Origin.COPIED_FROM_PARENT) {
            throw new IllegalArgumentException("only a copy from the parent SKU is saved here");
        }
        return save(copy, null, Objects.requireNonNull(parentSku, "parentSku"), clock.instant());
    }

    /**
     * {@code sheet} saved as the SKU's sheet in force, under {@code cost-sheet:<sku>} its caller holds: the sheet in
     * force before it superseded, the history written (by {@code actor}, null for a copy), an extension's band carried,
     * the open pricing request fulfilled, {@code CostSheetPublished} published.
     */
    private CostSheet save(CostSheet sheet, UUID actor, String sourceSku, Instant now) {
        SkuCostSheetJpaEntity previous = sheets.findActiveForUpdate(sheet.sku()).orElse(null);
        sheets.saveAndFlush(CostSheetPersistenceMapper.toNewRow(sheet));
        sheetChanges.save(new SkuCostSheetChangeJpaEntity(Identifiers.newId(), sheet.id(), sheet.sku(),
                sheet.origin().name(), actor, now, sheet.note()));
        boolean previousOverride = false;
        if (previous != null) {
            CostSheet replaced = CostSheetPersistenceMapper.toDomain(previous);
            replaced.supersede(sheet, now);
            previous.supersede(sheet.id(), now);
            sheets.saveAndFlush(previous);
            sheetChanges.save(new SkuCostSheetChangeJpaEntity(Identifiers.newId(), previous.getId(),
                    previous.getSku(), "SUPERSEDED", actor, now, null));
            List<SkuMarginOverrideJpaEntity> band = bands.findBySheetsWithBreaks(List.of(previous.getId()));
            if (!band.isEmpty() && sheet.origin() == CostSheet.Origin.EXTENDED
                    && previous.getId().equals(sheet.sourceSheetId())) {
                carryBand(CostSheetPersistenceMapper.toDomain(band.get(0)), replaced, sheet, actor, now);
            } else {
                previousOverride = !band.isEmpty();
            }
        }
        CostRequestService.Fulfilment fulfilled = costRequests.fulfilWith(sheet, now);
        events.publishEvent(new CostSheetPublished(sheet.id(), sheet.sku(), sheet.customerId(), sheet.validUntil(),
                sheet.origin().name(), sourceSku, fulfilled.fulfilled(), previousOverride, actor, now,
                fulfilled.stillMissing()));
        return sheet;
    }

    /**
     * The old sheet's SKU band onto its extension (KE-HOACH 3.2c T1b): the same pair, pairs per break and reason, set
     * by whoever set it, as a band keeping the old one; one band history row per pair, by whoever extended.
     */
    private void carryBand(SkuMarginBand old, CostSheet oldSheet, CostSheet extension, UUID actor, Instant now) {
        SkuMarginBand carried = old.keptOn(Identifiers.newId(), extension, oldSheet, old.reason(), old.setBy(), now);
        SkuMarginOverrideJpaEntity row = new SkuMarginOverrideJpaEntity(carried.id(), extension.id());
        CostSheetPersistenceMapper.apply(carried, row);
        bands.saveAndFlush(row);
        policyChanges.save(new MarginPolicyChangeJpaEntity(Identifiers.newId(),
                bandLog(extension.id(), null, carried.pair(), carried.reason()), actor, now));
        carried.breakPairs().forEach((minCartons, pair) -> policyChanges.save(new MarginPolicyChangeJpaEntity(
                Identifiers.newId(), bandLog(extension.id(), minCartons, pair, carried.reason()), actor, now)));
    }

    private static MarginPolicyChangeJpaEntity.Values bandLog(UUID sheetId, Integer minCartons, MarginPair pair,
                                                              String note) {
        return new MarginPolicyChangeJpaEntity.Values(MarginLayer.SKU.name(), null, sheetId, minCartons, "MARKUP",
                null, null, pair.minPercent(), pair.targetPercent(), null, null, note, null);
    }

    /**
     * One sheet with its breaks' bands and its history.
     *
     * @throws BusinessException {@code COST_SHEET_NOT_FOUND}
     */
    @Transactional(readOnly = true)
    public SheetView get(UUID id) {
        CostSheet sheet = sheets.findWithBreaks(List.of(id)).stream().findFirst()
                .map(CostSheetPersistenceMapper::toDomain)
                .orElseThrow(() -> new BusinessException(ErrorCode.COST_SHEET_NOT_FOUND, "Cost sheet " + id
                        + " not found"));
        return views(List.of(sheet), true).get(0);
    }

    /** Every sheet of a SKU, newest first (THIET-KE k.1 {@code GET /customer-skus/{sku}/cost-sheets}). */
    @Transactional(readOnly = true)
    public List<SheetView> ofSku(String sku) {
        String code = sku == null ? "" : sku.strip();
        customerSkus.find(code).orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_SKU_NOT_FOUND,
                "Customer SKU " + code + " not found"));
        return views(sheets.findAllOfSkuWithBreaks(code).stream().map(CostSheetPersistenceMapper::toDomain).toList(),
                false);
    }

    /**
     * The sheets in force, one per SKU, filtered as the screen asks (THIET-KE k.1). The print product type and the
     * layer are worked out from another module's facts, so with either filter the candidates are narrowed first and
     * the page is read among them; either way a fixed number of statements.
     */
    @Transactional(readOnly = true)
    public Page<SheetView> list(CostSheetFilter filter, Pageable pageable) {
        LocalDate today = BusinessCalendar.date(clock.instant());
        Boolean valid = filter.state() == null ? null : switch (filter.state()) {
            case VALID -> Boolean.TRUE;
            case EXPIRED -> Boolean.FALSE;
            case SUPERSEDED -> null;
        };
        if (filter.state() == State.SUPERSEDED) {
            return Page.empty(pageable);
        }
        Specification<SkuCostSheetJpaEntity> spec = CostSheetSpecs.active()
                .and(CostSheetSpecs.customer(filter.customerId()))
                .and(CostSheetSpecs.skuContains(filter.sku()))
                .and(CostSheetSpecs.validOn(today, valid))
                .and(CostSheetSpecs.endingWithin(today, filter.expiringWithinDays()))
                .and(CostSheetSpecs.hasOwnBand(filter.hasOwnBand()));
        if (filter.printProductTypeId() != null || filter.layer() != null) {
            List<SkuCostSheetJpaEntity> candidates = sheets.findAll(spec);
            Set<UUID> kept = narrow(candidates, filter);
            if (kept.isEmpty()) {
                return new PageImpl<>(List.of(), pageable, 0);
            }
            spec = spec.and(Specs.in("id", kept));
        }
        Page<SkuCostSheetJpaEntity> page = sheets.findAll(spec, pageable);
        if (page.isEmpty()) {
            return new PageImpl<>(List.of(), pageable, page.getTotalElements());
        }
        Map<UUID, CostSheet> read = sheets.findWithBreaks(page.map(SkuCostSheetJpaEntity::getId).getContent())
                .stream().map(CostSheetPersistenceMapper::toDomain)
                .collect(Collectors.toMap(CostSheet::id, Function.identity()));
        List<CostSheet> ordered = page.getContent().stream().map(row -> read.get(row.getId())).toList();
        return new PageImpl<>(views(ordered, false), pageable, page.getTotalElements());
    }

    /** The candidates of the print product type and the layer asked. */
    private Set<UUID> narrow(List<SkuCostSheetJpaEntity> candidates, CostSheetFilter filter) {
        Set<String> skus = candidates.stream().map(SkuCostSheetJpaEntity::getSku).collect(Collectors.toSet());
        Map<String, MarginPolicy.PrintProductTypeRef> types = reader.types(skus).refs();
        MarginPolicy policy = filter.layer() == null ? null
                : reader.policy(candidates.stream().map(SkuCostSheetJpaEntity::getId).toList());
        Set<UUID> kept = new HashSet<>();
        for (SkuCostSheetJpaEntity row : candidates) {
            MarginPolicy.PrintProductTypeRef type = types.get(row.getSku());
            if (filter.printProductTypeId() != null
                    && (type == null || !type.id().equals(filter.printProductTypeId()))) {
                continue;
            }
            if (policy != null && policy.resolve(row.getId(), Integer.MAX_VALUE, type).layer() != filter.layer()) {
                continue;
            }
            kept.add(row.getId());
        }
        return kept;
    }

    /** The views of {@code read}, in its order: their SKUs' types, bands, customers and people read once for all. */
    private List<SheetView> views(List<CostSheet> read, boolean withHistory) {
        if (read.isEmpty()) {
            return List.of();
        }
        LocalDate today = BusinessCalendar.date(clock.instant());
        Set<String> skus = read.stream().map(CostSheet::sku).collect(Collectors.toSet());
        MarginPolicyReader.SkuTypes types = reader.types(skus);
        CostBands bandsRead = reader.bandsOfSheets(read, types, today);
        MarginPolicy policy = bandsRead.policy();
        Map<UUID, String> customerNames = customers.fullNames(read.stream().map(CostSheet::customerId)
                .collect(Collectors.toSet()));
        Set<UUID> sourceIds = read.stream().map(CostSheet::sourceSheetId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, String> sourceSkus = sourceIds.isEmpty() ? Map.of() : sheets.findAllById(sourceIds).stream()
                .collect(Collectors.toMap(SkuCostSheetJpaEntity::getId, SkuCostSheetJpaEntity::getSku));

        List<SkuCostSheetChangeJpaEntity> costHistory = List.of();
        List<MarginPolicyChangeJpaEntity> bandHistory = List.of();
        if (withHistory) {
            costHistory = sheetChanges.findBySheet(read.get(0).id());
            bandHistory = policyChanges.findBySheet(read.get(0).id());
        }
        Set<UUID> people = new HashSet<>();
        read.forEach(sheet -> {
            if (sheet.enteredBy() != null) {
                people.add(sheet.enteredBy());
            }
            SkuMarginBand band = policy.bandOf(sheet.id());
            if (band != null) {
                people.add(band.setBy());
            }
        });
        costHistory.stream().map(SkuCostSheetChangeJpaEntity::getChangedBy).filter(Objects::nonNull)
                .forEach(people::add);
        bandHistory.stream().map(MarginPolicyChangeJpaEntity::getChangedBy).forEach(people::add);
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);

        List<SheetView> views = new ArrayList<>(read.size());
        for (CostSheet sheet : read) {
            List<BreakView> breaks = sheet.breaks().stream()
                    .map(b -> new BreakView(b.minCartons(), b.unitCost(), BandView.of(bandsRead.bandOf(sheet, b))))
                    .toList();
            SkuMarginBand band = policy.bandOf(sheet.id());
            OverrideView override = band == null ? null : override(band, names);
            List<HistoryEntry> history = withHistory ? history(costHistory, bandHistory, names) : List.of();
            SourceSheetView source = sheet.sourceSheetId() == null ? null
                    : new SourceSheetView(sheet.sourceSheetId(), sourceSkus.get(sheet.sourceSheetId()));
            views.add(new SheetView(sheet.id(), sheet.sku(), sheet.customerSkuId(), sheet.customerId(),
                    customerNames.get(sheet.customerId()), types.bySku().get(sheet.sku()), sheet.status(),
                    stateOf(sheet, today), sheet.origin(), source, sheet.validFrom(), sheet.validUntil(), breaks,
                    override, sheet.enteredBy(), MarginPolicyService.of(names, sheet.enteredBy()), sheet.enteredAt(), sheet.note(),
                    sheet.version(), history));
        }
        return views;
    }

    static State stateOf(CostSheet sheet, LocalDate today) {
        if (sheet.status() == CostSheet.Status.SUPERSEDED) {
            return State.SUPERSEDED;
        }
        return sheet.isValidOn(today) ? State.VALID : State.EXPIRED;
    }

    private static OverrideView override(SkuMarginBand band, Map<UUID, String> names) {
        List<BreakPairView> pairs = band.breakPairs().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> new BreakPairView(e.getKey(), e.getValue().minPercent(), e.getValue().targetPercent()))
                .toList();
        MarginPair pair = band.pair();
        return new OverrideView(band.id(), pair.minPercent(), pair.targetPercent(), pairs, band.reason(),
                band.setBy(), MarginPolicyService.of(names, band.setBy()), band.setAt(), band.keptFromBandId(), band.fromPriceReviewId(),
                band.version());
    }

    private static List<HistoryEntry> history(List<SkuCostSheetChangeJpaEntity> costs,
                                              List<MarginPolicyChangeJpaEntity> bandChanges,
                                              Map<UUID, String> names) {
        List<HistoryEntry> entries = new ArrayList<>();
        costs.forEach(c -> entries.add(new HistoryEntry("COST", c.getAction(), null, null, null, null, null,
                c.getChangedBy(), MarginPolicyService.of(names, c.getChangedBy()), c.getChangedAt(), c.getNote())));
        bandChanges.forEach(c -> entries.add(new HistoryEntry("BAND", c.getMinAfter() == null ? "REMOVED" : "SET",
                c.getMinCartons(), c.getMinBefore(), c.getTargetBefore(), c.getMinAfter(), c.getTargetAfter(),
                c.getChangedBy(), MarginPolicyService.of(names, c.getChangedBy()), c.getChangedAt(), c.getNote())));
        entries.sort(Comparator.comparing(HistoryEntry::at).reversed());
        return entries;
    }
}
