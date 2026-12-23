package com.stockflow.order.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.PlateCostsChanged;
import com.stockflow.contracts.PlateMakingUnpaid;
import com.stockflow.contracts.PlatePriceMissing;
import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.DesignPrints;
import com.stockflow.design.spi.PlateSets;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.PlateChoice;
import com.stockflow.order.internal.domain.PlateFeeState;
import com.stockflow.order.internal.domain.PlateFeeRule;
import com.stockflow.order.internal.domain.PlateLimits;
import com.stockflow.order.internal.domain.PlateOptions;
import com.stockflow.order.internal.domain.PlatePrice;
import com.stockflow.order.internal.domain.PlatePriceList;
import com.stockflow.order.internal.domain.PlateRetiredKind;
import com.stockflow.order.internal.domain.PlateSet;
import com.stockflow.order.internal.domain.PlateSetCause;
import com.stockflow.order.internal.domain.PlateSetChangeAction;
import com.stockflow.order.internal.domain.PlateSetStatus;
import com.stockflow.order.internal.domain.PlateUsage;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.order.internal.entity.PlateSetChangeJpaEntity;
import com.stockflow.order.internal.entity.PlateSetJpaEntity;
import com.stockflow.order.internal.entity.PlateSettingJpaEntity;
import com.stockflow.order.internal.repository.PlateSetChangeJpaRepository;
import com.stockflow.order.internal.repository.PlateSetJpaRepository;
import com.stockflow.order.internal.repository.PlateSetLocks;
import com.stockflow.order.internal.repository.PlateSettingJpaRepository;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.order.internal.repository.ProductionOrderReferences;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The plate sets (KE-HOACH 3.11; LUONG-NGHIEP-VU 4; THIET-KE c.12, k.8), kept by the Production Coordinator: born at a
 * design's approval ({@link #recordAtApproval}, through {@code design :: spi PlateSets}), chosen for each production
 * order line ({@link #assign}), made when the first production order printing with them goes into production
 * ({@link #markMade}), and looked after on the "Khuôn" screen - extended, made again, retired, transferred. Their cost is
 * not the coordinator's: every set is born at the Sales Manager's price of one plate times its plates
 * ({@link PlatePricing}; owner decision 23/12/2026), with no cost while the list has none, and only the Sales Manager
 * corrects one by hand.
 *
 * <p><b>Locks</b> (KE-HOACH 5.2; SOAT-CODE-2 #3), on every path that writes a set: the advisory locks
 * {@code plate-set:<sku>} of every SKU of the sets touched, sorted, then the sets' rows {@code FOR UPDATE} in id order,
 * refreshed ({@link PlateSetLocks}). The deferred {@code tg_plate_set_sku_unique_live} takes the same advisory lock at
 * commit. One order everywhere:</p>
 *
 * <pre>
 * customer_order -&gt; production_order -&gt; plate-set:&lt;sku&gt; (sorted) -&gt; plate_set rows (id order)
 *     -&gt; plate-price:&lt;method&gt; (shared, a birth or a price taken)
 *     -&gt; production_order_line rows -&gt; goods receipt -&gt; inventory SKU locks -&gt; stock_package
 * </pre>
 *
 * <p>A production order path holds its sales order and production order first; receiving a production order not yet
 * in production takes its plate locks right after the production order, before the receipt and the stock
 * ({@code ProductionOrderReceivingService}); the approval path holds the design's draft row first; the screen's paths
 * hold nothing before. A path that moves production order lines from one set to another (a remake, a retirement, the
 * check before production) holds the plate locks of the lines' SKUs first and writes the lines after - never the
 * other way round: a line row is written under its production order's lock or under its SKU's plate lock, and a path
 * holding a line row never waits for a plate lock. Nothing here locks an order, a production order or a design.</p>
 *
 * <p>A birth reads its price under the shared lock {@code plate-price:<method>}; saving a price takes it exclusively
 * ({@link PlatePriceService}) and asks for no plate lock while it holds it, and the sets it concerns are priced after
 * its commit, in a transaction of their own that takes the plate locks first ({@link #takePrice}). So a set born while a
 * price is being saved has the new price or is found by that later step, never neither, and the two never wait for
 * each other.</p>
 *
 * <p>EXPIRED is worked out when read, from the method's limits as they are now ({@code product :: api}), what the set
 * printed ({@link PlateUsageQuery}) and the extension: {@link PlateSet#expired}.</p>
 *
 * <p><b>A set built on a base</b> ({@link PlateSet#baseSetId}: a PARTIAL set, and every set made from one - its remake,
 * new plates at another workshop; SOAT-CODE-9 #2) prints with that base's other plates, and the base with its own base,
 * down the chain ({@link #printingWith}). <b>One whose base was retired or expired</b> (owner decision D3) prints nothing - its production orders are not
 * sent or started ({@link #requireSendable}, {@link #prepareForProduction}) - until one of two ways out: the base is
 * made again, and every live PARTIAL set built on it adopts the remake in the same transaction ({@link #remake}); or
 * the revision gets a full set of its own, which replaces the PARTIAL set ({@link #fullSet}). Both lock the set, the
 * PARTIAL sets built on it and (for the full set) its base the same way: every SKU of them, sorted, then the rows.</p>
 */
@Service
public class PlateSetService implements PlateFees {

    /**
     * What the screen shows of a plate set (THIET-KE k.8). {@code history} and {@code productionOrders}: detail only.
     *
     * @param cost        null while the price list has no price for the set
     * @param unitPrice   the listed price of one plate the cost was made from; null with no price, and for a cost
     *                    corrected by hand
     * @param remakePrice what making the plates again would cost at the list's price now; null unless they are to be
     *                    made again, or given a full set
     */
    public record PlateSetView(UUID id, List<SkuView> skus, String methodCode, String plateReuse, int plateCount,
                               BigDecimal cost, BigDecimal unitPrice, PlateSetCause cause, boolean companyBorne,
                               PlateSetStatus status, boolean expired, UUID holderWorkshopId, String holderWorkshopName,
                               UUID holderWarehouseId, String holderWarehouseName, LocalDate madeOn,
                               LocalDate lastUsedOn, long unitsPrinted, LocalDate keepUntil, LocalDate extendedUntil,
                               Long extendedUnits, RetiredView retired, UUID feeOrderId, PlateFeeState feeState,
                               UUID borneForQuoteId, UUID borneForOrderId, UUID basedOnSetId,
                               UUID baseSetId, UUID originSnapshotId, String note, UUID enteredBy, String enteredByName,
                               Instant enteredAt, long version, List<HistoryView> history,
                               List<ProductionOrderUseView> productionOrders, RemakePriceView remakePrice,
                               BaseView base, List<UUID> partialSetIds) {
    }

    /**
     * The base a set built on one prints with the rest of its plates from (owner decision D3), on the set's own view;
     * null for any other set.
     *
     * @param cause          a remake's cause once the set adopted the base made again
     * @param missing        the base is retired or expired: the revision's production orders are not sent
     * @param fullSetCauses  what "làm đủ bộ" ({@link #fullSet}) may carry now - who pays, by why the base was retired;
     *                       empty unless the PARTIAL set is live and its base retired and not made again
     */
    public record BaseView(UUID setId, PlateSetCause cause, PlateSetStatus status, boolean expired,
                           PlateRetiredKind retiredKind, boolean missing, List<PlateSetCause> fullSetCauses) {
    }

    /** Plates to make again and what the list says they cost; {@code unitPrice} and {@code amount} null with no price. */
    public record RemakePriceView(int plateCount, BigDecimal unitPrice, BigDecimal amount) {
    }

    public record SkuView(UUID customerSkuId, String sku) {
    }

    public record RetiredView(PlateRetiredKind kind, String reason, UUID by, String byName, Instant at) {
    }

    public record HistoryView(PlateSetChangeAction action, BigDecimal costBefore, BigDecimal costAfter,
                              UUID holderBefore, String holderBeforeName, UUID holderAfter, String holderAfterName,
                              LocalDate extendedUntilBefore, LocalDate extendedUntilAfter, Long extendedUnitsBefore,
                              Long extendedUnitsAfter, String note, UUID productionOrderId, UUID by, String byName,
                              Instant at) {
    }

    /** A production order that printed (or is to print) with the set, or with a PARTIAL set built on it. */
    public record ProductionOrderUseView(UUID productionOrderId, String code, String status,
                                         Instant productionStartedAt, String sku, UUID plateSetId,
                                         long unitsPrinted) {
    }

    /** The list's filters (THIET-KE k.8); null: none. {@code status}: NOT_MADE, IN_USE, EXPIRED, RETIRED. */
    public record Filter(UUID holderWorkshopId, String status, Integer expiringWithinDays, String sku, UUID customerId) {
    }

    public record SettingView(int expiryNoticeDays, long version) {
    }

    /**
     * The set a production order line prints with, chosen at its workshop (THIET-KE c.12 "Gán và làm").
     *
     * @param holderDiffers the set is kept by another workshop (for a PARTIAL set not made: its parent's set is):
     *                      it is transferred when the order goes into production, unless the coordinator chooses new
     *                      plates there ({@link #newAtWorkshop})
     */
    public record Assignment(UUID setId, PlateSetStatus status, boolean holderDiffers, UUID holderId) {
    }

    /**
     * A set the production order screen shows beside a line.
     *
     * @param keeperId the workshop keeping the plates: the set's holder, or for a PARTIAL set not made its parent
     *                 set's; null when nobody keeps them (not made, or made for every run)
     * @param printingAt the workshops with a production order printing with these plates now, its goods not all in
     */
    public record LinePlate(UUID setId, PlateSetStatus status, boolean expired, UUID holderWorkshopId,
                            String holderWorkshopName, LocalDate keepUntil, UUID keeperId, Set<UUID> printingAt) {

        /**
         * Another workshop than {@code workshopId} may still be printing with the plates: worth a warning, never a
         * refusal - the system knows what was received, not whether that workshop has finished with them.
         */
        public boolean inUseElsewhere(UUID workshopId) {
            return printingAt.stream().anyMatch(printing -> !printing.equals(workshopId));
        }

        /** The plates are kept by another workshop than {@code workshopId}: moved there, or made again there. */
        public boolean holderDiffers(UUID workshopId) {
            return keeperId != null && !keeperId.equals(workshopId);
        }
    }

    private static final Set<String> STATUS_FILTERS = Set.of("NOT_MADE", "IN_USE", "EXPIRED", "RETIRED");

    private final PlateSetJpaRepository sets;
    private final PlateSetLocks locks;
    private final PlateSetChangeJpaRepository changes;
    private final PlateSettingJpaRepository settings;
    private final PlateUsageQuery usage;
    private final PrintMethods printMethods;
    private final CustomerSkus customerSkus;
    private final WarehouseDirectory warehouses;
    private final WorkshopRepository workshops;
    private final WorkshopService workshopService;
    private final ProductionOrderReferences references;
    private final IdentityService identity;
    private final DesignPrints designPrints;
    private final PlatePricing pricing;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    @SuppressWarnings("java:S107") // the collaborators of the plate sets
    PlateSetService(PlateSetJpaRepository sets, PlateSetLocks locks, PlateSetChangeJpaRepository changes,
                    PlateSettingJpaRepository settings, PlateUsageQuery usage, PrintMethods printMethods,
                    CustomerSkus customerSkus, WarehouseDirectory warehouses, WorkshopRepository workshops,
                    WorkshopService workshopService, ProductionOrderReferences references, IdentityService identity,
                    DesignPrints designPrints, PlatePricing pricing, ApplicationEventPublisher events, Clock clock) {
        this.sets = sets;
        this.locks = locks;
        this.changes = changes;
        this.settings = settings;
        this.usage = usage;
        this.printMethods = printMethods;
        this.customerSkus = customerSkus;
        this.warehouses = warehouses;
        this.workshops = workshops;
        this.workshopService = workshopService;
        this.references = references;
        this.identity = identity;
        this.designPrints = designPrints;
        this.pricing = pricing;
        this.events = events;
        this.clock = clock;
    }

    // ---- the design approval ---------------------------------------------------------------------------------------

    /**
     * What the coordinator may choose for a design of {@code methodCode} revising {@code parentSnapshotId}, drawn on
     * {@code sourceVariantId}: the variant says the print product type, and so the price of one plate.
     */
    @Transactional(readOnly = true)
    public PlateSets.Options optionsFor(String methodCode, UUID parentSnapshotId, UUID sourceVariantId) {
        Function<String, PlateLimits> limitsOf = limits();
        PlateLimits limits = limitsOf.apply(methodCode);
        LocalDate today = today();
        PlateSets.Parent parent = null;
        PlateOptions.ParentSet parentSet = null;
        if (parentSnapshotId != null) {
            CustomerSku parentSku = customerSkus.ofSnapshot(parentSnapshotId).orElse(null);
            if (parentSku != null) {
                List<PlateSet> parentSets = loaded(usage.setsOfSkus(List.of(parentSku.sku()))
                        .getOrDefault(parentSku.sku(), List.of()));
                Map<UUID, PlateUsage> used = usage.usage(ids(parentSets));
                PlateSet primary = primaryOf(parentSets, used, today, limitsOf);
                PlateSets.ParentSet shown = null;
                if (primary != null) {
                    PlateLimits primaryLimits = limitsOf.apply(primary.methodCode());
                    PlateUsage primaryUse = used.get(primary.id());
                    boolean expired = primary.expired(primaryLimits, primaryUse, today);
                    parentSet = new PlateOptions.ParentSet(primary, expired, baseUnusable(primary, limitsOf, today));
                    shown = new PlateSets.ParentSet(primary.id(), primary.status().name(), expired,
                            nameOf(workshopsOf(Collections.singletonList(primary.holderWorkshopId()))
                                    .get(primary.holderWorkshopId())), primaryUse.lastUsedOn(),
                            primaryUse.unitsPrinted(), primary.keepUntil(primaryLimits, primaryUse), primary.cost());
                }
                parent = new PlateSets.Parent(parentSku.sku(), shown);
            }
        }
        PlateOptions options = PlateOptions.of(limits.perRun(), parentSnapshotId != null, parentSet);
        return new PlateSets.Options(new PlateSets.Method(methodCode, limits.perRun() ? PrintMethodSummary.PER_RUN
                : PrintMethodSummary.REUSABLE), parent, options.allowed().stream().map(PlateSetService::spi).toList(),
                options.refused().entrySet().stream().collect(Collectors.toMap(e -> spi(e.getKey()),
                        Map.Entry::getValue)), pricing.ofVariant(methodCode, sourceVariantId));
    }

    /**
     * Writes the coordinator's choice for the SKU the approval just issued, in the approval's transaction: the SKU is
     * born with its set (SOAT-THIET-KE #3).
     *
     * @throws BusinessException {@code PLATE_CHOICE_REQUIRED}; {@code PLATE_CHOICE_NOT_ALLOWED} ({@code details.reason});
     *         {@code PLATE_SET_INVALID}
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID recordAtApproval(PlateSets.RecordPlates command) {
        if (command.choice() == null) {
            throw new BusinessException(ErrorCode.PLATE_CHOICE_REQUIRED, "Choose the plates of SKU " + command.sku());
        }
        PlateChoice choice = PlateChoice.valueOf(command.choice().name());
        if (choice == PlateChoice.PARTIAL && command.partialPlates() != null
                && (command.partialPlates() < 1 || command.partialPlates() > command.plateCount())) {
            throw invalid("plateCount", "Range", "A partial remake makes 1 to " + command.plateCount() + " plates");
        }
        Function<String, PlateLimits> limitsOf = limits();
        PlateLimits limits = limitsOf.apply(command.methodCode());
        CustomerSku parentSku = command.parentSnapshotId() == null ? null
                : customerSkus.ofSnapshot(command.parentSnapshotId()).orElse(null);
        List<String> skus = new ArrayList<>(List.of(command.sku()));
        if (parentSku != null) {
            skus.add(parentSku.sku());
            // The SKUs of the bases the parent's PARTIAL sets print with: whether a base is retired is read below.
            List<UUID> ofParent = usage.setsOfSkus(List.of(parentSku.sku())).getOrDefault(parentSku.sku(), List.of());
            usage.skusOf(usage.basesOf(ofParent).values()).values()
                    .forEach(refs -> refs.forEach(ref -> skus.add(ref.sku())));
        }
        lockSkus(skus);
        List<PlateSet> parentSets = List.of();
        Map<UUID, PlateUsage> used = Map.of();
        if (parentSku != null) {
            List<UUID> parentIds = usage.setsOfSkus(List.of(parentSku.sku())).getOrDefault(parentSku.sku(), List.of());
            parentSets = locks.findAllByIdForUpdate(parentIds).stream().map(PlateSetService::toDomain).toList();
            used = usage.usage(parentIds);
        }
        LocalDate today = today();
        PlateSet primary = primaryOf(parentSets, used, today, limitsOf);
        PlateOptions.ParentSet parentSet = primary == null ? null : new PlateOptions.ParentSet(primary,
                primary.expired(limitsOf.apply(primary.methodCode()), used.get(primary.id()), today),
                baseUnusable(primary, limitsOf, today));
        PlateOptions options = PlateOptions.of(limits.perRun(), command.parentSnapshotId() != null, parentSet);
        if (!options.allows(choice)) {
            String reason = options.refused().get(choice);
            throw new BusinessException(ErrorCode.PLATE_CHOICE_NOT_ALLOWED, "Plate choice " + choice + " is not "
                    + "available for SKU " + command.sku() + ": " + reason, List.of(),
                    Map.of("reason", reason, "choice", choice.name()));
        }
        Instant now = clock.instant();
        if (choice == PlateChoice.REUSE_PARENT) {
            for (PlateSet set : parentSets) {
                if (set.live() && !set.perRun()
                        && !set.expired(limitsOf.apply(set.methodCode()), used.get(set.id()), today)) {
                    usage.addSku(set.id(), command.customerSkuId(), command.sku());
                    record(set, set, PlateSetChangeAction.SKU_ADDED, "SKU " + command.sku() + " reuses the set",
                            null, command.by(), now);
                }
            }
            return primary.id();
        }
        PlateSetCause cause = switch (choice) {
            case NEW -> PlateSetCause.NEW_DESIGN;
            case PARTIAL -> PlateSetCause.PARTIAL;
            default -> PlateSetCause.PER_RUN;
        };
        int plates = choice == PlateChoice.PARTIAL && command.partialPlates() != null ? command.partialPlates()
                : command.plateCount();
        PlateSet born = PlateSet.born(Identifiers.newId(), command.methodCode(), limits.perRun(), plates,
                pricing.atBirth(command.methodCode(), List.of(command.sku())), cause, false, command.snapshotId(),
                choice == PlateChoice.PARTIAL ? primary.id() : null, command.by(), now);
        insert(born, List.of(new PlateUsageQuery.SkuRef(command.customerSkuId(), command.sku())), null, now);
        return born.id();
    }

    // ---- production orders ---------------------------------------------------------------------------------------

    /**
     * The set each SKU's line prints with at {@code workshopId}, under the locks of the production order path (its
     * sales order and production order are held already): the set kept there, else the one not made yet, else the one
     * made for every run, else the one kept elsewhere (to be transferred). An expired set is chosen all the same and
     * shown: the coordinator extends it or makes it again.
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID} ({@code details.sku}) for a SKU with no live set
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Assignment> assign(UUID workshopId, Collection<String> skus) {
        Map<String, Assignment> chosen = chosenAt(workshopId, skus);
        skus.stream().filter(sku -> !chosen.containsKey(sku)).sorted().findFirst().ifPresent(sku -> {
            throw new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "SKU " + sku + " has no plate set to "
                    + "print with", List.of(), Map.of("sku", sku, "status", "NONE"));
        });
        return chosen;
    }

    /** {@link #assign}, the set of each SKU only and one with no live set left out: its order's workshop changes. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, UUID> chooseLive(UUID workshopId, Collection<String> skus) {
        Map<String, UUID> chosen = new HashMap<>();
        chosenAt(workshopId, skus).forEach((sku, assignment) -> chosen.put(sku, assignment.setId()));
        return chosen;
    }

    /** The workshops keeping a live set of each of {@code skus}; a SKU whose plates nobody keeps is absent. */
    @Transactional(readOnly = true)
    public Map<String, Set<UUID>> keptBy(Collection<String> skus) {
        Map<String, List<UUID>> bySku = usage.setsOfSkus(skus);
        Map<UUID, UUID> holders = new HashMap<>();
        loaded(bySku.values().stream().flatMap(List::stream).distinct().toList()).stream()
                .filter(s -> s.live() && s.holderWorkshopId() != null)
                .forEach(s -> holders.put(s.id(), s.holderWorkshopId()));
        Map<String, Set<UUID>> found = new HashMap<>();
        bySku.forEach((sku, sets) -> sets.stream().map(holders::get).filter(Objects::nonNull)
                .forEach(holder -> found.computeIfAbsent(sku, key -> new HashSet<>()).add(holder)));
        return found;
    }

    /** {@link #keptBy}, each workshop as the warehouse it stands in: where printing a SKU needs no plates moved or made. */
    @Transactional(readOnly = true)
    public Map<String, Set<UUID>> holdersOf(Collection<String> skus) {
        Map<String, Set<UUID>> kept = keptBy(skus);
        Map<UUID, Workshop> keepers = workshopsOf(kept.values().stream().flatMap(Set::stream).toList());
        Map<String, Set<UUID>> found = new HashMap<>();
        kept.forEach((sku, holders) -> found.put(sku, holders.stream().map(id -> keepers.get(id).warehouseId())
                .collect(Collectors.toSet())));
        return found;
    }

    private Map<String, Assignment> chosenAt(UUID workshopId, Collection<String> skus) {
        Map<String, Assignment> chosen = new LinkedHashMap<>();
        if (skus.isEmpty()) {
            return chosen;
        }
        lockSkus(skus);
        Map<String, List<UUID>> bySku = usage.setsOfSkus(skus);
        Set<UUID> all = new TreeSet<>();
        bySku.values().forEach(all::addAll);
        Map<UUID, PlateSet> locked = locks.findAllByIdForUpdate(all).stream().map(PlateSetService::toDomain)
                .collect(Collectors.toMap(PlateSet::id, Function.identity()));
        Map<UUID, PlateUsage> used = usage.usage(locked.keySet());
        Map<UUID, PlateSet> bases = basesOf(locked.values());
        for (String sku : new TreeSet<>(skus)) {
            List<PlateSet> live = bySku.getOrDefault(sku, List.of()).stream().map(locked::get)
                    .filter(Objects::nonNull).filter(PlateSet::live).toList();
            PlateSet set = chooseAt(live, workshopId, used);
            if (set == null) {
                continue;
            }
            chosen.put(sku, new Assignment(set.id(), set.status(), holderDiffers(set, workshopId, bases),
                    keeperOf(set, bases)));
        }
        return chosen;
    }

    /**
     * "Làm khuôn mới ở đó": new plates at {@code workshopId} for a SKU whose set is kept by another workshop, borne by
     * the company (REMAKE_PRODUCER), NOT_MADE until the order goes into production. They cost the list's price; with
     * none the order goes ahead and the set takes its cost when the price is saved. Takes the locks of {@link #assign}.
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID} unless the SKU's set is kept elsewhere and it has none
     *         at {@code workshopId} nor one not made
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID newAtWorkshop(String sku, UUID workshopId, UUID by) {
        Assignment current = assign(workshopId, List.of(sku)).get(sku);
        if (!current.holderDiffers() || current.status() != PlateSetStatus.IN_USE) {
            throw new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "SKU " + sku + " already has a plate set "
                    + "at the workshop, or one not made yet", List.of(),
                    Map.of("sku", sku, "status", current.status().name()));
        }
        PlateSet base = toDomain(sets.findById(current.setId()).orElseThrow());
        CustomerSku own = customerSkus.find(sku).orElseThrow();
        Instant now = clock.instant();
        // SOAT-CODE-9 #2: new plates of a set built on a base complete the same base (tg_plate_set_remake_keeps_base).
        PlateSet born = PlateSet.born(Identifiers.newId(), base.methodCode(), false, base.plateCount(),
                pricing.atBirth(base.methodCode(), List.of(sku)), PlateSetCause.REMAKE_PRODUCER, true, null,
                base.id(), base.baseSetId(), by, now);
        insert(born, List.of(new PlateUsageQuery.SkuRef(own.id(), sku)), "New plates at another workshop than the "
                + "one keeping set " + base.id(), now);
        return born.id();
    }

    /**
     * Takes the plate locks of production order {@code productionOrderId}'s lines - the SKUs of every set its lines print
     * with or could print with, then those sets' rows - right after the production order's lock and before anything
     * else, so a path that goes on to the goods receipt and the stock never waits for a plate lock while holding them
     * (SOAT-CODE-2 #3). Taking them again later in the transaction waits for nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockForProduction(UUID productionOrderId) {
        lockLineSets(productionOrderId);
    }

    /**
     * Refuses to send production order {@code productionOrderId} while a line would print with plates retired or
     * expired (SOAT-CODE-2 #1; LUONG-NGHIEP-VU 4.3: the coordinator decides at the production order - "Vẫn dùng được"
     * extends the set, "Làm lại khuôn" makes it again). Sending is the moment the plates are promised to the
     * workshop, so expiry is checked here, on the day of sending; once sent, the start checks only that the plates
     * still exist ({@link #prepareForProduction}). A PARTIAL set prints with its base's other plates, so its base is
     * checked the same way.
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID} ({@code details}: sku, plateSetId, status, expired,
     *         basePlateSetId when the base is the reason)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireSendable(UUID productionOrderId) {
        LineSets locked = lockLineSets(productionOrderId);
        Map<UUID, PlateUsage> used = usage.usage(locked.sets().keySet());
        Function<String, PlateLimits> limitsOf = limits();
        LocalDate today = today();
        for (PlateUsageQuery.LineRef line : locked.lines()) {
            PlateSet set = locked.sets().get(line.plateSetId());
            requireLive(line.sku(), set, locked.sets());
            for (PlateSet printing : printingWith(set, locked.sets())) {
                if (printing.expired(limitsOf.apply(printing.methodCode()), used.get(printing.id()), today)) {
                    throw refused(line.sku(), set, printing, true);
                }
            }
        }
    }

    /**
     * Before production order {@code productionOrderId} goes into production at {@code workshopId} - on each of the
     * three paths, before the production order is saved: what makes the plates ({@link #markMade}) runs after the
     * start is written, when a line's set can no longer change (tg_production_order_line_plate_set). Under the plate
     * locks, each line:
     * <ul>
     *   <li>prints with the set kept by {@code workshopId} when the SKU has one and the line names another: making or
     *       moving the other there would give the SKU two live sets at one workshop (SOAT-CODE-2 #8);</li>
     *   <li>prints with another live set of its SKU, chosen as at the draw-up, when its own was retired since;</li>
     *   <li>is refused when it still prints with retired plates, or a PARTIAL set whose base was retired, or when
     *       moving or making its set at the workshop would give another SKU of the set two live sets there.</li>
     * </ul>
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID}
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void prepareForProduction(UUID productionOrderId, UUID workshopId) {
        LineSets locked = lockLineSets(productionOrderId);
        Map<UUID, PlateUsage> used = usage.usage(locked.sets().keySet());
        for (PlateUsageQuery.LineRef line : locked.lines()) {
            PlateSet set = locked.sets().get(line.plateSetId());
            List<PlateSet> live = locked.liveOf(line.sku());
            PlateSet keptHere = live.stream().filter(s -> !s.perRun() && workshopId.equals(s.holderWorkshopId()))
                    .findFirst().orElse(null);
            PlateSet chosen = set;
            if (set.status() == PlateSetStatus.RETIRED) {
                chosen = Objects.requireNonNullElse(chooseAt(live, workshopId, used), set);
            } else if (keptHere != null && !set.perRun() && !keptHere.id().equals(set.id())) {
                chosen = keptHere;
            }
            if (!chosen.id().equals(set.id())) {
                usage.pointLine(line.lineId(), chosen.id());
            }
            requireLive(line.sku(), chosen, locked.sets());
            for (PlateSet printing : printingWith(chosen, locked.sets())) {
                requireNoClash(line.sku(), chosen, printing, workshopId);
            }
        }
    }

    /**
     * Makes the sets of a production order that went into production: each set not made becomes IN_USE, kept by
     * {@code workshopId} from the Vietnam day of {@code startedAt}; a set kept by another workshop - or the parent's set
     * of a PARTIAL one - is transferred to it (THIET-KE c.12; the default "Chuyển khuôn sang"). A PARTIAL set's base not
     * made yet - a retired base made again, which the PARTIAL set adopted (owner decision D3) - is made here too: the
     * revision prints with it, so its first start makes it, as it makes the revision's own plates. Called on all three
     * paths into production (KE-HOACH 3.11.3; SOAT-THIET-KE): the start of mass printing, the customer approving the
     * print sample, goods received before either. Idempotent: a set made already and kept there is left as it is.
     *
     * <p>The lines' sets are read as stored, under the plate locks of their SKUs - never from the production order the
     * caller holds in memory, which a remake or a retirement may have overtaken (SOAT-CODE-2 #7) - and the sets are
     * refreshed under their row locks. {@link #prepareForProduction} ran before the start was written; a set retired
     * all the same is refused here as at the commit ({@code tg_production_order_plates_made}).</p>
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID} for a line printing with retired plates
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void markMade(UUID productionOrderId, UUID workshopId, Instant startedAt, UUID by) {
        LineSets locked = lockLineSets(productionOrderId);
        LocalDate day = BusinessCalendar.date(startedAt);
        Instant now = clock.instant();
        // SOAT-CODE-12 F5: a fee order cancelled before the plates were made gives the fee back here, under the locks,
        // before the plates are made - the release after the cancellation's commit may not have run yet.
        Map<UUID, PlateSet> current = settleCancelledCarriers(locked.sets(), now);
        Set<UUID> moved = new HashSet<>();
        Set<UUID> owed = new TreeSet<>();
        for (PlateUsageQuery.LineRef line : locked.lines()) {
            PlateSet set = current.get(line.plateSetId());
            requireLive(line.sku(), set, current);
            for (PlateSet printing : printingWith(set, current)) {
                makeOrMove(printing, workshopId, day, productionOrderId, by, now, moved);
                if (printing.feeOwed()) {
                    owed.add(printing.id());
                }
            }
        }
        // C5: production is not stopped for plates nobody pays for; the order's Sales and the managers are told.
        if (!owed.isEmpty()) {
            List<PlateUsageQuery.OrderNeedingSet> order = usage.orderOfProductionOrder(productionOrderId).stream()
                    .toList();
            owed.forEach(setId -> announce(setId, PlateMakingUnpaid.Cause.ORDER_MADE_IT, null, order));
        }
    }

    /** What each set of {@code setIds} looks like on a production order line, read without a lock. */
    @Transactional(readOnly = true)
    public Map<UUID, LinePlate> linePlates(Collection<UUID> setIds) {
        Map<UUID, LinePlate> found = new HashMap<>();
        if (setIds.isEmpty()) {
            return found;
        }
        List<PlateSet> loaded = loaded(new ArrayList<>(new LinkedHashSet<>(setIds)));
        Map<UUID, PlateUsage> used = usage.usage(ids(loaded));
        Map<UUID, Workshop> keepers = workshopsOf(loaded.stream().map(PlateSet::holderWorkshopId).toList());
        Map<UUID, PlateSet> bases = basesOf(loaded);
        Map<UUID, Set<UUID>> printing = usage.printingAt(ids(loaded));
        LocalDate today = today();
        Function<String, PlateLimits> limitsOf = limits();
        for (PlateSet set : loaded) {
            PlateLimits limits = limitsOf.apply(set.methodCode());
            PlateUsage use = used.get(set.id());
            found.put(set.id(), new LinePlate(set.id(), set.status(), set.expired(limits, use, today),
                    set.holderWorkshopId(), nameOf(keepers.get(set.holderWorkshopId())), set.keepUntil(limits, use),
                    keeperOf(set, bases), printing.getOrDefault(set.id(), Set.of())));
        }
        return found;
    }

    // ---- the screen "Khuôn" ----------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageResponse<PlateSetView> list(Filter filter, int page, int size) {
        if (filter.status() != null && !STATUS_FILTERS.contains(filter.status())) {
            throw invalid("status", "OneOf", "status is one of " + STATUS_FILTERS);
        }
        if (filter.expiringWithinDays() != null && filter.expiringWithinDays() < 0) {
            throw invalid("expiringWithinDays", "Min", "expiringWithinDays is at least 0");
        }
        // The customer's own SKU codes, one read bounded by that customer (SOAT-CODE-2 #10), not every SKU's owner.
        Collection<String> customerSkuCodes = filter.customerId() == null ? null
                : customerSkus.codesOf(filter.customerId());
        Map<String, PlateLimits> limits = new HashMap<>();
        sets.methodCodes().forEach(code -> limits.put(code, limitsOf(code)));
        PlateUsageQuery.Page found = usage.page(new PlateUsageQuery.Filter(filter.holderWorkshopId(), filter.status(),
                filter.expiringWithinDays(), filter.sku(), customerSkuCodes), limits, today(), page, size);
        List<PlateSetView> views = views(loaded(found.ids()), false,
                code -> limits.computeIfAbsent(code, this::limitsOf));
        return PageResponse.of(views, page, size, found.total());
    }

    /** @throws BusinessException {@code PLATE_SET_NOT_FOUND} */
    @Transactional(readOnly = true)
    public PlateSetView get(UUID id) {
        PlateSetJpaEntity row = sets.findById(id).orElseThrow(() -> notFound(id));
        return views(List.of(toDomain(row)), true, limits()).getFirst();
    }

    /**
     * "Vẫn dùng được" ({@link PlateSet#extended}); a note is required.
     *
     * @throws BusinessException {@code PLATE_SET_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code PLATE_SET_STATE_INVALID};
     *         {@code PLATE_SET_INVALID}
     */
    @Transactional
    public PlateSetView extend(UUID id, long version, LocalDate until, Long units, String note, UUID by) {
        String why = requireText(note, "note");
        PlateSet set = lockOne(id, version);
        PlateSet next = set.extended(until, units, today());
        save(next);
        record(set, next, PlateSetChangeAction.EXTENDED, why, null, by, clock.instant());
        return get(id);
    }

    /**
     * "Nhập chi phí làm lại": new plates for a set expired (it is retired REPLACED), worn or damaged by the workshop
     * (retired already), for its SKUs not taken off sale for good. The new set is NOT_MADE; the lines of production
     * orders not yet in production printing with the old set print with the new one.
     *
     * <p>A set retired for another reason ({@code OTHER}) is made again as the coordinator says who pays: REMAKE_WORN
     * the customer, REMAKE_WORKSHOP the company (SOAT-CODE-2 #6; LUONG-NGHIEP-VU 4.3 knows only those two payers). A
     * BLOCKED SKU may be sold again, so it keeps its plates; only OBSOLETE ends them (#4). A set is made again once
     * (#9): a second remake of the same old set - a retry, a second click - is refused, as
     * {@code uk_plate_set_one_remake} refuses it.</p>
     *
     * <p>Every live PARTIAL set built on the old set adopts the new one as its base in the same transaction (owner
     * decision D3; {@code tg_plate_set_partial_follows_remake}): the revisions printing with the old set's other plates
     * print with the new ones. The new set is NOT_MADE; a production order of such a revision is sent again at once,
     * and the first one going into production makes it ({@link #markMade}). Locks: the SKUs of the old set and of those
     * PARTIAL sets, sorted, then their rows.</p>
     *
     * <p>A set built on a base is remade on the base in force - the end of that base's remake chain (SOAT-CODE-12 F7):
     * a PARTIAL set retired before its base was made again did not adopt the remake, and its own remake does, with a
     * BASE_ADOPTED history row. A fee order of the family cancelled before its set was made is given back first (C5).
     * A remake the customer owes is told to the Sales of the live orders already printing with it, and to the Sales
     * Managers: they were signed before it was decided, so none of them carries it (SOAT-CODE-12 F1).</p>
     *
     * @param companyBorne    REMAKE_EXPIRED only: the company bears it - only for the quote or order named, standing on
     *                        these plates by their keep-until day (LUONG-NGHIEP-VU 4.3; SOAT-LUONG-A A2; SOAT-CODE-12
     *                        F3), and with a reason; worn or expired plates are otherwise the customer's, and only Sales
     *                        waive that, by a fee below the plates' cost that the Sales Manager approves
     * @param borneForQuoteId with {@code companyBorne}: the quote it is borne for, SENT or ACCEPTED, sent on or before
     *                        the keep-until day, of a SKU printing with the set; else null
     * @param borneForOrderId with {@code companyBorne}, instead of a quote: the live order it is borne for, with a batch
     *                        still to produce (an earlier one may have run), agreed on or before the keep-until day, of
     *                        a SKU printing with the set - the order that carried the set's making too, only then
     *                        (SOAT-CODE-14 U3, {@link PlateSet.ExpiryClaim}); else null
     * @throws BusinessException {@code PLATE_SET_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code PLATE_SET_STATE_INVALID}
     *         when the set is not in the state the cause names, was made again already, every SKU of it was taken
     *         off sale, or the quote or order named does not stand on it (reason {@code NO_QUOTE_BEFORE_EXPIRY});
     *         {@code PLATE_SET_INVALID}
     */
    @Transactional
    @SuppressWarnings("java:S107") // one argument per fact of the request
    public PlateSetView remake(UUID id, long version, PlateSetCause cause, boolean companyBorne,
                               UUID borneForQuoteId, UUID borneForOrderId, String note, UUID by) {
        if (cause != PlateSetCause.REMAKE_EXPIRED && cause != PlateSetCause.REMAKE_WORN
                && cause != PlateSetCause.REMAKE_WORKSHOP) {
            throw invalid("cause", "OneOf", "A remake is REMAKE_EXPIRED, REMAKE_WORN or REMAKE_WORKSHOP");
        }
        // The base's SKUs too: a remake of the base in force serialises with this one (F7).
        Map<UUID, PlateSet> family = lockFamily(id, true);
        PlateSet set = family.get(id);
        if (set == null) {
            throw notFound(id);
        }
        requireVersion(set.version(), version);
        Instant now = clock.instant();
        family = settleCancelledCarriers(family, now);
        set = family.get(id);
        LocalDate today = today();
        boolean ready = switch (cause) {
            case REMAKE_EXPIRED -> set.status() == PlateSetStatus.IN_USE && !set.perRun()
                    && set.expired(limitsOf(set.methodCode()), usage.usage(List.of(id)).get(id), today);
            case REMAKE_WORN -> set.retiredKind() == PlateRetiredKind.WORN
                    || set.retiredKind() == PlateRetiredKind.OTHER;
            default -> set.retiredKind() == PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP
                    || set.retiredKind() == PlateRetiredKind.OTHER;
        };
        if (!ready || set.perRun()) {
            throw new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "Plate set " + id + " is not to be made "
                    + "again for " + cause, List.of(), Map.of("status", set.status().name(), "cause", cause.name()));
        }
        if (usage.remade(id)) {
            throw new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "Plate set " + id + " was made again "
                    + "already", List.of(), Map.of("status", set.status().name(), "cause", cause.name()));
        }
        List<PlateUsageQuery.SkuRef> active = carriedSkus(id);
        if (active.isEmpty()) {
            throw new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "No SKU of plate set " + id + " is still "
                    + "sold", List.of(), Map.of("status", set.status().name()));
        }
        String why = note == null || note.isBlank() ? null : requireText(note, "note");
        boolean borne = cause == PlateSetCause.REMAKE_EXPIRED && companyBorne;
        if (!borne && (borneForQuoteId != null || borneForOrderId != null)) {
            throw invalid("borneForQuoteId", "Null", "Only the company's remake of expired plates names the quote or "
                    + "order it is borne for");
        }
        if (borne) {
            // SOAT-LUONG-A A2, SOAT-CODE-12 F3: the coordinator does not waive the customer's remake; the company bears
            // expired plates only for the quote or order named, standing on them by their keep-until day
            // (ordering.plate_set_expiry_standing, also read by tg_plate_set_expired_borne).
            if ((borneForQuoteId == null) == (borneForOrderId == null)) {
                throw invalid("borneForQuoteId", "OneOf", "Name the quote, or the order, the company bears the remake "
                        + "for");
            }
            PlateSet.requireExpiryBorne(why, usage.expiryClaim(id, borneForQuoteId, borneForOrderId).stands());
        }
        if (cause == PlateSetCause.REMAKE_EXPIRED) {
            PlateSet retired = set.retired(PlateRetiredKind.REPLACED, why, by, now);
            save(retired);
            record(set, retired, PlateSetChangeAction.RETIRED, why == null ? "Made again: expired" : why, null, by, now);
        }
        // SOAT-CODE-9 #2: a remake of a set built on a base prints on the same base, with as many plates - the base in
        // force, made again since if it was (SOAT-CODE-12 F7).
        UUID base = baseInForce(set.baseSetId());
        PlateSet born = PlateSet.born(Identifiers.newId(), set.methodCode(), false, set.plateCount(),
                priceAtBirth(set.methodCode(), active), cause, borne, null, set.id(), base, by, now);
        insert(born, active, why, now, borneForQuoteId, borneForOrderId);
        if (!Objects.equals(base, set.baseSetId())) {
            record(born, born, PlateSetChangeAction.BASE_ADOPTED, "Base " + set.baseSetId() + " made again as " + base
                    + " before this set was", null, by, now);
        }
        usage.repoint(set.id(), born.id(), active.stream().map(PlateUsageQuery.SkuRef::sku).toList());
        adoptPartials(set.id(), born, family, by, now);
        announceOwedMaking(takeOverRetired(set, born, by, now));
        return get(born.id());
    }

    /**
     * The base a set built on {@code baseId} prints on now: {@code baseId}, or the end of its remake chain when it was
     * made again (a full set of a PARTIAL base included); null for none.
     */
    private UUID baseInForce(UUID baseId) {
        UUID current = baseId;
        for (int depth = 0; current != null && depth < 20; depth++) {
            UUID remake = usage.remakesOf(List.of(current)).get(current);
            if (remake == null) {
                return current;
            }
            current = remake;
        }
        return current;
    }

    /**
     * C5, SOAT-CODE-12 F1: a making the customer owes, just decided, is told to the Sales of every live order already
     * printing with it - none of them carries it - and to the Sales Managers.
     */
    private void announceOwedMaking(PlateSet born) {
        if (born.feeOwed()) {
            announce(born.id(), PlateMakingUnpaid.Cause.ORDER_NEEDS_IT, null, usage.ordersNeeding(born.id(), null));
        }
    }

    /**
     * "Làm đủ bộ" (owner decision D3): a full set of plates of its own for the revision SKU(s) of PARTIAL set
     * {@code id}, whose base was retired and is not made again - the other way out of a PARTIAL set that prints nothing.
     * The new set is modelled exactly as a remake of the PARTIAL set: NOT_MADE, cause {@code REMAKE_WORN} (the customer
     * pays) or {@code REMAKE_WORKSHOP} (the company bears it, {@code companyBorne}), {@code based_on_set_id} = the
     * PARTIAL set, which is retired REPLACED in the same transaction, as a REMAKE_EXPIRED retires the set it replaces.
     * Who pays follows why the base was retired ({@link PlateRetiredKind#fullSetCauses}); the coordinator chooses
     * between the two only where the 4.3 table does not decide (OTHER, the parent SKU taken off sale).
     *
     * <p>It carries every SKU of the PARTIAL set still sold, the plates the revision's approved design confirms (its
     * snapshot's plate count; the base's when the snapshot does not say), and the lines of production orders not yet
     * in production that printed with the PARTIAL set print with it - as a remake takes the old set's place; a line
     * already in production keeps the PARTIAL set, which keeps its history. A PARTIAL set built on the replaced one
     * adopts the full set as its base. The PARTIAL set is made "again" once: a second full set, or a remake of it, is
     * refused ({@code uk_plate_set_one_remake}); the base may still be made again for the parent SKU afterwards,
     * and no PARTIAL set follows it then.</p>
     *
     * <p>Locks: the SKUs of the PARTIAL set, of its base and of the PARTIAL sets built on it, sorted, then their rows -
     * the order of {@link #remake}, so a full set and a remake of its base serialise: whichever comes second sees what
     * the first did (a base made again leaves no full set to make; a full set leaves no PARTIAL set to adopt).</p>
     *
     * @throws BusinessException {@code PLATE_SET_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code PLATE_SET_STATE_INVALID}
     *         ({@code details.reason}: {@code NOT_PARTIAL}, {@code BASE_LIVE}, {@code BASE_REMADE},
     *         {@code CAUSE_NOT_FOR_BASE}, {@code NO_SKU_SOLD}); {@code PLATE_SET_INVALID} (cause, note)
     */
    @Transactional
    public PlateSetView fullSet(UUID id, long version, PlateSetCause cause, String note, UUID by) {
        if (cause != PlateSetCause.REMAKE_WORN && cause != PlateSetCause.REMAKE_WORKSHOP) {
            throw invalid("cause", "OneOf", "A full set is REMAKE_WORN (the customer pays) or REMAKE_WORKSHOP (the "
                    + "company bears it)");
        }
        String why = note == null || note.isBlank() ? null : requireText(note, "note");
        Map<UUID, PlateSet> family = lockFamily(id, true);
        PlateSet set = family.get(id);
        if (set == null) {
            throw notFound(id);
        }
        requireVersion(set.version(), version);
        Instant now = clock.instant();
        family = settleCancelledCarriers(family, now);
        set = family.get(id);
        if (!set.partial() || set.retiredKind() == PlateRetiredKind.REPLACED) {
            throw fullSetRefused(set, null, cause, "NOT_PARTIAL", "is not a set built on a base still to be replaced");
        }
        if (!set.live()) {
            return fullSetOfRetired(set, cause, why, by, now);
        }
        PlateSet base = family.get(set.baseSetId());
        // SOAT-CODE-9 #5: an expired base stays IN_USE; its end of storage is the customer's, so REMAKE_WORN only.
        boolean baseExpired = base.live() && !base.perRun() && base.status() == PlateSetStatus.IN_USE
                && base.expired(limitsOf(base.methodCode()), usage.usage(List.of(base.id())).get(base.id()), today());
        if (base.live() && !baseExpired) {
            throw fullSetRefused(set, base, cause, "BASE_LIVE", "prints with base " + base.id() + ", which is neither "
                    + "retired nor expired");
        }
        if (usage.remade(base.id())) {
            throw fullSetRefused(set, base, cause, "BASE_REMADE", "rests on base " + base.id() + ", which was made "
                    + "again");
        }
        List<PlateSetCause> causes = baseExpired ? List.of(PlateSetCause.REMAKE_WORN) : base.retiredKind().fullSetCauses();
        if (!causes.contains(cause)) {
            throw fullSetRefused(set, base, cause, "CAUSE_NOT_FOR_BASE", "cannot be replaced as " + cause
                    + " when its base is " + (baseExpired ? "expired" : "retired " + base.retiredKind()));
        }
        List<PlateUsageQuery.SkuRef> active = carriedSkus(id);
        if (active.isEmpty()) {
            throw fullSetRefused(set, base, cause, "NO_SKU_SOLD", "prints no SKU still sold");
        }
        String baseState = baseExpired ? "expired" : "retired " + base.retiredKind();
        String retiredWhy = why != null ? why : "Replaced by a full set: base " + base.id() + " " + baseState;
        PlateSet retired = set.retired(PlateRetiredKind.REPLACED, why, by, now);
        save(retired);
        record(set, retired, PlateSetChangeAction.RETIRED, retiredWhy, null, by, now);
        PlateSet born = PlateSet.born(Identifiers.newId(), set.methodCode(), false, fullPlateCount(set, base),
                priceAtBirth(set.methodCode(), active), cause, cause == PlateSetCause.REMAKE_WORKSHOP, null, set.id(),
                null, by, now);
        insert(born, active, why != null ? why : "Full set of the revision: base " + base.id() + " " + baseState, now);
        usage.repoint(set.id(), born.id(), active.stream().map(PlateUsageQuery.SkuRef::sku).toList());
        adoptPartials(set.id(), born, family, by, now);
        takeOverFee(set, born, by, now);
        announceOwedMaking(toDomain(sets.findById(born.id()).orElseThrow()));
        return get(born.id());
    }

    /**
     * SOAT-CODE-12 F7: the full set of a PARTIAL set retired for its own plates (worn, damaged, another reason) and not
     * made again - the other way out besides its remake on the base in force. Who pays follows why the PARTIAL set was
     * retired ({@link PlateRetiredKind#fullSetCauses}); the set is retired already, so nothing is retired here.
     */
    private PlateSetView fullSetOfRetired(PlateSet set, PlateSetCause cause, String why, UUID by, Instant now) {
        if (usage.remade(set.id())) {
            throw fullSetRefused(set, null, cause, "BASE_REMADE", "was made again already");
        }
        if (!set.retiredKind().byPerson() || !set.retiredKind().fullSetCauses().contains(cause)) {
            throw fullSetRefused(set, null, cause, "CAUSE_NOT_FOR_BASE", "cannot be replaced as " + cause
                    + " when it was retired " + set.retiredKind());
        }
        List<PlateUsageQuery.SkuRef> active = carriedSkus(set.id());
        if (active.isEmpty()) {
            throw fullSetRefused(set, null, cause, "NO_SKU_SOLD", "prints no SKU still sold");
        }
        PlateSet base = toDomain(sets.findById(set.baseSetId()).orElseThrow());
        PlateSet born = PlateSet.born(Identifiers.newId(), set.methodCode(), false, fullPlateCount(set, base),
                priceAtBirth(set.methodCode(), active), cause, cause == PlateSetCause.REMAKE_WORKSHOP, null, set.id(),
                null, by, now);
        insert(born, active, why != null ? why : "Full set of the revision: set " + set.id() + " retired "
                + set.retiredKind(), now);
        usage.repoint(set.id(), born.id(), active.stream().map(PlateUsageQuery.SkuRef::sku).toList());
        announceOwedMaking(takeOverRetired(set, born, by, now));
        return get(born.id());
    }

    /**
     * QUYET-DINH-16-12 C6 (SOAT-CODE-13 N2): a set retired by a person before it was ever made, whose making a live
     * order carries, is made again - a remake, or the full set of a retired PARTIAL set - as the customer's: the new set
     * takes that order over as its carrier and the retired one carries nothing any more, each with its history row
     * (FEE_RECORDED, FEE_RELEASED). The customer pays once for one making: the order paid for plates never made, and
     * the new set is them. A carrier cancelled meanwhile (left on the retired set, which settlement skips) is not taken
     * over: the new making is owed. The database says the same ({@code tg_plate_set_fee_taken_over},
     * {@code tg_plate_set_fee_order}). A company-borne new set takes nothing over.
     *
     * @return the new set as it is now
     */
    private PlateSet takeOverRetired(PlateSet retired, PlateSet born, UUID by, Instant now) {
        if (born.companyBorne() || born.perRun() || retired.feeState() != PlateFeeState.CARRIED
                || retired.status() != PlateSetStatus.RETIRED || retired.madeOn() != null
                || !usage.cancelledOrders(List.of(retired.feeOrderId())).isEmpty()) {
            return born;
        }
        PlateSet carried = born.feeRecorded(retired.feeOrderId());
        save(carried);
        record(born, carried, PlateSetChangeAction.FEE_RECORDED, "Carried by the order of set " + retired.id()
                + ", retired before it was made", null, by, now);
        PlateSet released = retired.feeHandedOver(carried);
        save(released);
        record(retired, released, PlateSetChangeAction.FEE_RELEASED, "Handed over to set " + born.id()
                + ", made in its place", null, by, now);
        return carried;
    }

    /**
     * SOAT-CODE-9 #3: a full set replacing a set never made whose fee a live order carries takes over that order as its
     * fee carrier - the order paid for the revision's plates, and the full set is them: nobody is charged twice, and
     * the next quote does not charge it again. What the full set costs beyond the replaced set is the company's
     * ({@code order :: api PlateCostsBorne}, FULL_SET_EXCESS). A full set the company bears may carry no fee
     * ({@code ck_plate_set_fee_order}): the order keeps its fee on the replaced set, which is never made, and the report
     * counts the same excess - what the full set cost beyond what that order paid (QUYET-DINH-16-12 C3, MAJOR #4). A
     * fee order cancelled before the PARTIAL set was made was given back first ({@link #settleCancelledCarriers}): the
     * full set is then owed, like any customer's making no order carries.
     */
    private void takeOverFee(PlateSet replaced, PlateSet fullSet, UUID by, Instant now) {
        if (replaced.feeState() != PlateFeeState.CARRIED || replaced.status() != PlateSetStatus.NOT_MADE
                || fullSet.companyBorne()) {
            return;
        }
        PlateSet carried = fullSet.feeRecorded(replaced.feeOrderId());
        save(carried);
        record(fullSet, carried, PlateSetChangeAction.FEE_RECORDED, "Carried by the order of replaced set "
                + replaced.id(), null, by, now);
    }

    /**
     * The SKUs a set made again carries: those still sold, and an obsolete one an open order still prints (SOAT-CODE-9
     * #6: D4 keeps the plates of an order signed before the SKU ended).
     */
    private List<PlateUsageQuery.SkuRef> carriedSkus(UUID setId) {
        List<PlateUsageQuery.SkuRef> skus = usage.skusOf(List.of(setId)).getOrDefault(setId, List.of());
        Map<String, CustomerSku> sold = customerSkus.findAll(skus.stream().map(PlateUsageQuery.SkuRef::sku).toList());
        Set<String> ordered = usage.skusStillOrdered(skus.stream().map(PlateUsageQuery.SkuRef::sku).toList());
        boolean anySold = skus.stream().anyMatch(s -> sold.containsKey(s.sku()) && !ended(sold.get(s.sku())));
        if (!anySold) {
            return List.of();
        }
        return skus.stream().filter(s -> sold.containsKey(s.sku())
                && (!ended(sold.get(s.sku())) || ordered.contains(s.sku()))).toList();
    }

    /**
     * "Đánh dấu hỏng / mòn / khác": retired for good, with the reason. A line of a production order not yet in
     * production that printed with it prints with another live set of its SKU, chosen at that order's workshop as at
     * the draw-up, when there is one; else it keeps the retired set, its draft still editable and its batch's window
     * still movable (SOAT-CODE-2 #2), and the order is not sent or started until the set is made again, which takes
     * its place ({@link #remake}).
     *
     * @throws BusinessException {@code PLATE_SET_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code PLATE_SET_STATE_INVALID};
     *         {@code PLATE_SET_INVALID} (a system kind, or no reason)
     */
    @Transactional
    public PlateSetView retire(UUID id, long version, PlateRetiredKind kind, String reason, UUID by) {
        if (kind == null || !kind.byPerson()) {
            throw invalid("kind", "OneOf", "A set is retired WORN, DAMAGED_OR_LOST_BY_WORKSHOP or OTHER");
        }
        PlateSet set = lockOne(id, version);
        Instant now = clock.instant();
        PlateSet next = set.retired(kind, reason, by, now);
        save(next);
        record(set, next, PlateSetChangeAction.RETIRED, next.retiredReason(), null, by, now);
        healLinesOf(id);
        return get(id);
    }

    /**
     * "Chuyển khuôn sang": another ACTIVE workshop, of any warehouse, keeps the set; none of its SKUs has a live set there
     * already.
     *
     * @throws BusinessException {@code PLATE_SET_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code WORKSHOP_NOT_FOUND};
     *         {@code WORKSHOP_INACTIVE}; {@code PLATE_SET_STATE_INVALID}
     */
    @Transactional
    public PlateSetView transfer(UUID id, long version, UUID workshopId, String note, UUID by) {
        workshopService.require(workshopId);
        PlateSet set = lockOne(id, version);
        PlateSet next = set.transferredTo(workshopId);
        PlateSet clash = keptThereAlready(set, workshopId);
        if (clash != null) {
            throw new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "A SKU of plate set " + id + " already has "
                    + "a set kept by that workshop", List.of(), Map.of("status", set.status().name(),
                    "clashPlateSetId", clash.id()));
        }
        save(next);
        record(set, next, PlateSetChangeAction.TRANSFERRED, note == null || note.isBlank() ? null
                : requireText(note, "note"), null, by, clock.instant());
        return get(id);
    }

    /**
     * The cost corrected by hand, with the reason, by the Sales Manager: only while NOT_MADE, or for a set made for
     * every run, or the first cost of a set that has none. The set leaves the price list ({@link PlateSet#costCorrected}).
     *
     * @throws BusinessException {@code PLATE_SET_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code PLATE_SET_STATE_INVALID};
     *         {@code PLATE_SET_INVALID}
     */
    @Transactional
    public PlateSetView correctCost(UUID id, long version, BigDecimal cost, String reason, UUID by) {
        String why = requireText(reason, "reason");
        PlateSet set = lockOne(id, version);
        PlateSet next = set.costCorrected(cost);
        save(next);
        record(set, next, PlateSetChangeAction.COST_CORRECTED, why, null, by, clock.instant());
        events.publishEvent(new PlateCostsChanged(List.of(id)));
        return get(id);
    }

    /**
     * A price of {@code methodCode} was saved ({@code savedTypeId} null: the general one): the sets it concerns that wait
     * for a cost take it, and those nobody pays yet move to it ({@link PlateSet#waitsForPrice},
     * {@link PlateSet#followsPriceList}), each with its COST_CORRECTED history row by whoever saved the price.
     *
     * <p>Runs after that save committed ({@link PlatePriceSavedListener}). It reads the list as it is now rather than the
     * price the event was about, and judges every set again under its locks, so running it twice, or late after another
     * save, changes nothing it should not. A price removed meanwhile concerns no set. The draft quotes charging the sets
     * follow once this commits ({@link QuotePlateCostListener}).</p>
     *
     * @return how many sets changed cost
     */
    @Transactional
    public int takePrice(String methodCode, UUID savedTypeId, UUID by) {
        List<UUID> candidates = usage.takingListPrice(methodCode);
        if (candidates.isEmpty()) {
            return 0;
        }
        Map<UUID, PlateSet> locked = lockSkuSets(List.of(), candidates).sets();
        PlatePriceList list = pricing.lockedForReading(methodCode);
        Map<UUID, UUID> types = pricing.typesOf(skuCodes(candidates));
        Instant now = clock.instant();
        List<UUID> changed = new ArrayList<>();
        for (UUID id : new TreeSet<>(candidates)) {
            PlateSet set = locked.get(id);
            if (set == null || !(set.waitsForPrice() || set.followsPriceList())
                    || !list.takesRowOf(savedTypeId, types.get(id))) {
                continue;
            }
            BigDecimal price = list.unitPriceOf(types.get(id));
            if (set.unitPrice() != null && set.unitPrice().compareTo(price) == 0) {
                continue;
            }
            PlateSet next = set.priced(price);
            save(next);
            record(set, next, PlateSetChangeAction.COST_CORRECTED, "Plate price list: " + set.plateCount() + " x "
                    + price.toPlainString(), null, by, now);
            changed.add(id);
        }
        if (!changed.isEmpty()) {
            events.publishEvent(new PlateCostsChanged(changed));
        }
        return changed.size();
    }

    /** What one plate costs a set being born for {@code skus}, whose plate locks are held ({@link PlatePricing#atBirth}). */
    private BigDecimal priceAtBirth(String methodCode, List<PlateUsageQuery.SkuRef> skus) {
        return pricing.atBirth(methodCode, skus.stream().map(PlateUsageQuery.SkuRef::sku).toList());
    }

    private Map<UUID, List<String>> skuCodes(Collection<UUID> setIds) {
        Map<UUID, List<String>> codes = new HashMap<>();
        usage.skusOf(setIds).forEach((id, refs) -> codes.put(id, refs.stream().map(PlateUsageQuery.SkuRef::sku)
                .toList()));
        return codes;
    }

    /**
     * Retires, as SKU_RETIRED, each live set of {@code sku} that is no longer needed (KE-HOACH 3.11.6; LUONG-NGHIEP-VU
     * 4.3 "Mã hàng ngừng: bộ khuôn riêng của mã đó thôi dùng; bộ dùng chung giữ lại"): every SKU printing with it was
     * taken off sale for good - a BLOCKED SKU may be sold again, so a set it shares stays (SOAT-CODE-2 #5) - and no
     * order still needs it: no customer order of its SKUs is still open, no production order not yet in production
     * prints with it ({@link PlateUsageQuery#stillNeeded}; #4: the orders signed before the SKU ended are still
     * produced) - nor a live set built on it, whose revision prints with its plates (SOAT-CODE-9 #4). A set kept for such an order is retired by {@link PlateSetSkuRetirementJob} once the orders are done.
     * Idempotent; {@code tg_plate_set_sku_retired} states the same rule.
     */
    @Transactional
    public void skuRetired(String sku) {
        List<UUID> ofSku = usage.setsOfSkus(List.of(sku)).getOrDefault(sku, List.of());
        if (ofSku.isEmpty()) {
            return;
        }
        // SOAT-CODE-9 #4: the live sets built on them print their plates too, so their SKUs are locked and asked.
        Map<UUID, PlateSet> locked = lockSets(usage.builtOn(ofSku));
        Instant now = clock.instant();
        for (UUID id : ofSku) {
            PlateSet set = locked.get(id);
            if (set == null) {
                continue;
            }
            Set<UUID> printing = usage.builtOn(List.of(id));
            Map<UUID, List<PlateUsageQuery.SkuRef>> skusOf = usage.skusOf(printing);
            Set<String> codes = new HashSet<>();
            skusOf.values().forEach(list -> list.forEach(s -> codes.add(s.sku())));
            Map<String, CustomerSku> skus = customerSkus.findAll(codes);
            boolean allEnded = codes.stream().allMatch(code -> !skus.containsKey(code) || ended(skus.get(code)));
            if (set.live() && allEnded && !usage.stillNeeded(set.id())) {
                PlateSet next = set.retired(PlateRetiredKind.SKU_RETIRED, null, null, now);
                save(next);
                record(set, next, PlateSetChangeAction.RETIRED, null, null, null, now);
            }
        }
    }

    /** The SKUs taken off sale for good that a live set still prints: what the nightly retirement tries again. */
    @Transactional(readOnly = true)
    public List<String> obsoleteSkusWithLiveSets() {
        List<String> skus = usage.skusOfLiveSets();
        if (skus.isEmpty()) {
            return List.of();
        }
        Map<String, CustomerSku> found = customerSkus.findAll(skus);
        return skus.stream().filter(sku -> found.containsKey(sku) && ended(found.get(sku))).toList();
    }

    @Transactional(readOnly = true)
    public SettingView setting() {
        PlateSettingJpaEntity row = settings.findSingle().orElseThrow();
        return new SettingView(row.getExpiryNoticeDays(), row.getVersion());
    }

    /** @throws BusinessException {@code OPTIMISTIC_LOCK}; {@code PLATE_SET_INVALID} outside 1-365 days */
    @Transactional
    public SettingView updateSetting(long version, int expiryNoticeDays) {
        if (expiryNoticeDays < 1 || expiryNoticeDays > 365) {
            throw invalid("expiryNoticeDays", "Range", "A plate set is announced 1 to 365 days ahead");
        }
        PlateSettingJpaEntity row = settings.lockSingle().orElseThrow();
        requireVersion(row.getVersion(), version);
        row.apply(expiryNoticeDays);
        settings.flush();
        return new SettingView(row.getExpiryNoticeDays(), row.getVersion());
    }

    // ---- the plate fee (B2.5) -------------------------------------------------------------------------------------

    /**
     * What {@link PlateFeeRule} decides a quote's plate fees from: every plate set of each of {@code skus}, retired ones
     * included, each with the chain of bases it prints with (SOAT-CODE-9 #1, #2) and what is worked out when read -
     * expired today, the keep-until day, made again already. Who pays for each making is the set's own stored fee
     * state (C5), read as it is. A fixed number of statements whatever the number of SKUs. Reads only: a decision
     * taken on it is made good under the plate locks ({@link #recordFees}) and, at the last, by the database
     * ({@code tg_quote_plate_fee_once}, {@code tg_quote_plate_fee_recorded}).
     */
    @Override
    @Transactional(readOnly = true)
    public Map<String, List<PlateFeeRule.SetFacts>> feeFacts(Collection<String> skus) {
        Map<String, List<PlateFeeRule.SetFacts>> facts = new LinkedHashMap<>();
        if (skus.isEmpty()) {
            return facts;
        }
        Map<String, List<UUID>> bySku = usage.setsOfSkus(skus);
        Set<UUID> ids = new LinkedHashSet<>();
        bySku.values().forEach(ids::addAll);
        if (ids.isEmpty()) {
            return facts;
        }
        Set<UUID> all = new LinkedHashSet<>(ids);
        all.addAll(usage.basesOf(ids).values());
        Map<UUID, PlateSet> loaded = new HashMap<>();
        loaded(new ArrayList<>(all)).forEach(s -> loaded.put(s.id(), s));
        Map<UUID, PlateUsage> used = usage.usage(loaded.keySet());
        Set<UUID> remade = usage.remadeOf(loaded.keySet());
        Function<String, PlateLimits> limitsOf = limits();
        LocalDate today = today();
        Map<UUID, PlateFeeRule.SetFacts> bySet = new HashMap<>();
        Function<UUID, PlateFeeRule.SetFacts> factsOf = new Function<>() {
            @Override
            public PlateFeeRule.SetFacts apply(UUID id) {
                PlateFeeRule.SetFacts known = bySet.get(id);
                PlateSet set = loaded.get(id);
                if (known != null || set == null) {
                    return known;
                }
                PlateLimits limits = limitsOf.apply(set.methodCode());
                PlateUsage use = used.getOrDefault(id, PlateUsage.NONE);
                // A base is read before the set built on it; the database refuses a loop (ck_plate_set_base).
                PlateFeeRule.SetFacts base = set.baseSetId() == null || set.baseSetId().equals(id) ? null
                        : apply(set.baseSetId());
                PlateFeeRule.SetFacts read = new PlateFeeRule.SetFacts(set, set.expired(limits, use, today),
                        set.keepUntil(limits, use), remade.contains(id), base);
                bySet.put(id, read);
                return read;
            }
        };
        bySku.forEach((sku, setIds) -> facts.put(sku, setIds.stream().map(factsOf).filter(Objects::nonNull)
                .toList()));
        return facts;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, LocalDate> keptUntil(Collection<String> skus) {
        LocalDate today = today();
        Map<String, LocalDate> kept = new LinkedHashMap<>();
        feeFacts(skus).forEach((sku, sets) -> PlateFeeRule.keptUntil(sets, today).ifPresent(day -> kept.put(sku, day)));
        return kept;
    }

    /**
     * Order {@code orderId} carries the plate fee of each set of {@code charged} (set id to the SKU the quote charged
     * it on): recorded once, in the transaction that creates the order, after the order and the quote (KE-HOACH 3.11.5
     * "Đơn mang phí"; THIET-KE c.13). Locks every set {@code skus} print with - the sets of the order's SKUs, their
     * bases, and the charged ones: the SKUs' advisory locks {@code plate-set:<sku>}, sorted, then the rows in id order,
     * refreshed - the lock order of every plate writer, and decides on what it reads then: a second conversion charging
     * the same making waits here, then is refused. A fee order cancelled before its set was made is given back first
     * (C5, SOAT-CODE-12 F5: its release may still be on its way after the cancellation's commit). A set made for every
     * run, or one the company bears, is never recorded (the caller does not name it). A set made meanwhile that no
     * order carries is recorded all the same: this order pays for that making, once (SOAT-CODE-8 #1); a set retired
     * meanwhile is refused - its making will not happen (#5).
     *
     * <p>Then, SOAT-CODE-12 F6: a making the new order prints with that is still owed - its quote did not charge it
     * because another order carried it when it was sent, and that order was cancelled since - is not charged now
     * (the customer agreed to the quote as it was), but the order's Sales and the Sales Managers are told
     * ({@link PlateMakingUnpaid}, ORDER_NEEDS_IT), and the next quote or supplement carries it.</p>
     *
     * @param skus the SKUs the new order prints (a supplement's added ones)
     * @throws BusinessException {@code QUOTE_PLATE_FEE_REORDER} (details {@code sku}, {@code plateSetId},
     *         {@code feeOrderId}) when another order carries one of them, the company bears it, or it was retired
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordFees(UUID orderId, Map<UUID, String> charged, Collection<String> skus, UUID by) {
        Objects.requireNonNull(orderId, "orderId");
        if (charged.isEmpty() && skus.isEmpty()) {
            return;
        }
        SkuSets locked = lockSkuSets(skus, charged.keySet());
        Instant now = clock.instant();
        Map<UUID, PlateSet> current = settleCancelledCarriers(locked.sets(), now);
        for (UUID setId : new TreeSet<>(charged.keySet())) {
            PlateSet set = current.get(setId);
            if (set == null || set.perRun()) {
                continue;   // every run is a making of its own, charged on its order and recorded nowhere
            }
            String sku = charged.get(set.id());
            if (set.status() == PlateSetStatus.RETIRED) {
                // SOAT-CODE-8 #5: retired (made again, or replaced by a full set) since the quote was sent: the making
                // it charged will not happen; the quote is sent again and charges what replaced it.
                throw new BusinessException(ErrorCode.QUOTE_PLATE_FEE_REORDER, ("The plates of %s changed since the "
                        + "quote was sent: reopen the quote and send it again").formatted(sku), List.of(),
                        Map.of("sku", sku, "plateSetId", set.id()), "refusal.quote.plateSetChanged", sku);
            }
            if (set.companyBorne()) {
                throw new BusinessException(ErrorCode.QUOTE_PLATE_FEE_REORDER, ("The plates of %s are made at the "
                        + "company's cost: reopen the quote and take the plate fee off").formatted(sku), List.of(),
                        Map.of("sku", sku, "plateSetId", set.id()), "refusal.quote.plateFeeCompanyBorne", sku);
            }
            if (orderId.equals(set.feeOrderId())) {
                continue;
            }
            PlateSet next;
            try {
                next = set.feeRecorded(orderId);
            } catch (BusinessException carried) {
                throw new BusinessException(ErrorCode.QUOTE_PLATE_FEE_REORDER, ("The plate fee of %s is carried by "
                        + "another order already: reopen the quote and take the plate fee off").formatted(sku),
                        List.of(), Map.of("sku", sku, "plateSetId", set.id(), "feeOrderId", set.feeOrderId()),
                        "refusal.quote.plateFeeCarried", sku);
            }
            save(next);
            record(set, next, PlateSetChangeAction.FEE_RECORDED, null, null, by, now);
            current.put(next.id(), next);
        }
        Set<UUID> owed = new TreeSet<>();
        for (String sku : new TreeSet<>(skus)) {
            for (UUID setId : locked.bySku().getOrDefault(sku, List.of())) {
                PlateSet set = current.get(setId);
                if (set != null && set.live()) {
                    printingWith(set, current).stream().filter(PlateSet::feeOwed).map(PlateSet::id)
                            .forEach(owed::add);
                }
            }
        }
        if (!owed.isEmpty()) {
            List<PlateUsageQuery.OrderNeedingSet> order = List.of(new PlateUsageQuery.OrderNeedingSet(orderId,
                    references.orderNumbers(List.of(orderId)).getOrDefault(orderId, orderId.toString())));
            owed.forEach(setId -> announce(setId, PlateMakingUnpaid.Cause.ORDER_NEEDS_IT, null, order));
        }
    }

    /**
     * B2.5: order {@code orderId} was cancelled; each set whose fee it carried and that is still not made gives the
     * fee back, so the next quote of its SKU carries it again (KE-HOACH 3.11.5). A set made meanwhile keeps it: the
     * plates exist. Locks the sets as {@link #recordFees} does, and reads what the order carries again under the locks
     * (a full set may have taken a fee over meanwhile); idempotent - a set given back already no longer names the order,
     * whether this listener or a path that touched the set first gave it back (C5).
     *
     * <p>Coordinator choice C1 (SOAT-CODE-8 #1): production is not stopped. When other live orders print with a set
     * given back - its SKUs, or a revision built on it - they carry no fee for it, and whichever goes into production
     * first makes it unpaid: {@link PlateMakingUnpaid} tells their Sales and the Sales Managers at once, and the fee
     * stays required on the customer's next quote or supplement. Until an order carries it, such a making counts as the
     * company's ({@code order :: api PlateCostsBorne}).</p>
     *
     * @return how many sets gave their fee back
     */
    @Transactional
    public int releaseFees(UUID orderId) {
        if (usage.cancelledOrders(List.of(orderId)).isEmpty()) {
            return 0;
        }
        Set<UUID> carrying = new TreeSet<>(usage.setsCarryingFeeOf(orderId));
        Map<UUID, PlateSet> locked = new LinkedHashMap<>();
        while (!locked.keySet().containsAll(carrying)) {
            locked.putAll(lockSets(carrying));
            carrying.addAll(usage.setsCarryingFeeOf(orderId));
        }
        Instant now = clock.instant();
        int released = 0;
        for (PlateSet set : settleCancelledCarriers(locked, now).values()) {
            if (locked.get(set.id()).feeState() == PlateFeeState.CARRIED && orderId.equals(locked.get(set.id())
                    .feeOrderId()) && set.feeOrderId() == null) {
                released++;
            }
        }
        return released;
    }

    /**
     * QUYET-DINH-16-12 C6 (SOAT-CODE-13 U1): order {@code orderId} is about to be cancelled - its row is locked; the
     * plate locks of every set it carries the making of are taken now, after the order and before CANCELLED is written,
     * so the plate lock decides the race with a production start making those plates ({@link #markMade} reads the
     * carrier under the same locks): the start first, the plates are made for this order, which owes them for good
     * (the set stays CARRIED by the cancelled order, and the release after the commit leaves it); the cancellation
     * first, the start reads it CANCELLED and gives the making back before it makes the plates.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockCarriedBy(UUID orderId) {
        Set<UUID> carrying = new TreeSet<>(usage.setsCarryingFeeOf(orderId));
        Set<UUID> locked = new TreeSet<>();
        while (!locked.containsAll(carrying)) {
            locked.addAll(lockSets(carrying).keySet());
            carrying.addAll(usage.setsCarryingFeeOf(orderId));
        }
    }

    /**
     * SOAT-CODE-14 M3, SOAT-CODE-15 P1/P3: order {@code orderId}, cancelled in this transaction under the plate locks
     * {@link #lockCarriedBy} took, carried the making of plates made already. A making ends either paid by an order
     * that kept the plate fee, or borne by the company and reported: the company bears what the cancellation fee did
     * not cover. {@code feeKept} is what the customer is charged (no VAT in it; 0 with no settlement, or with the fee
     * the company's), spread over the order's made sets largest cost first ({@link PlateSet#uncoveredByCancellationFee}).
     * A set it covers in full keeps the cancelled order as its carrier; any other becomes BORNE for the difference
     * ({@link PlateSet#borneAfterCancellation}, reason {@code CARRIER_CANCELLED_AFTER_MADE}, dated by this
     * cancellation), with a FEE_RELEASED row, and its plates serve the next order with no fee. A set not made is not
     * touched here: it is given back, OWED (C5). How the cancellation settles money does not change, and a later change
     * of the settlement does not rewrite what was borne.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void settleMadeForCancelled(UUID orderId, BigDecimal feeKept, UUID by) {
        List<PlateSet> made = loaded(new ArrayList<>(new TreeSet<>(usage.setsCarryingFeeOf(orderId)))).stream()
                .filter(set -> set.feeState() == PlateFeeState.CARRIED && orderId.equals(set.feeOrderId())
                        && set.madeOn() != null)
                .toList();
        if (made.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        Map<UUID, BigDecimal> borne = PlateSet.uncoveredByCancellationFee(made, feeKept);
        for (PlateSet set : made) {
            BigDecimal amount = borne.get(set.id());
            if (amount == null) {
                continue;
            }
            PlateSet next = set.borneAfterCancellation(amount);
            PlateSetJpaEntity row = sets.findById(set.id()).orElseThrow();
            row.bearAfterCancellation(orderId, amount, now);
            apply(row, next);
            sets.flush();
            record(set, next, PlateSetChangeAction.FEE_RELEASED, "Order cancelled after the plates were made, its "
                    + "cancellation fee short of them: the company bears " + amount.toPlainString() + " of the making",
                    null, by, now);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>A making the order carries is one of the SKU's when the SKU prints with the set ({@link PlateUsageQuery#printedBy},
     * down the chain of bases). KEEP comes first: a making the order still prints with stays carried whoever's line
     * charged it, so the line charging it stays whole (QUYET-DINH-16-12 C6: the fee stays). A retired set never made is
     * no making any more: it neither keeps nor refuses.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public Map<String, Removal> feesOnRemoval(UUID orderId, Collection<String> removed, Collection<String> kept) {
        Map<String, Removal> found = new LinkedHashMap<>();
        if (orderId == null || removed.isEmpty()) {
            return found;
        }
        List<PlateSet> carried = loaded(usage.setsCarryingFeeOf(orderId)).stream()
                .filter(s -> s.status() != PlateSetStatus.RETIRED || s.madeOn() != null).toList();
        Set<UUID> keptPrints = carried.isEmpty() ? Set.of() : usage.printedBy(kept);
        for (String sku : new TreeSet<>(removed)) {
            Set<UUID> prints = carried.isEmpty() ? Set.of() : usage.printedBy(List.of(sku));
            List<PlateSet> mine = carried.stream().filter(s -> prints.contains(s.id())).toList();
            Removal removal = Removal.DROP;
            if (mine.stream().anyMatch(s -> keptPrints.contains(s.id()))) {
                removal = Removal.KEEP;
            } else if (mine.stream().anyMatch(s -> s.madeOn() != null)) {
                removal = Removal.MADE;
            }
            found.put(sku, removal);
        }
        return found;
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public List<String> keepersOf(UUID orderId, String removed, Collection<String> kept) {
        List<String> found = new ArrayList<>();
        if (orderId == null || removed == null) {
            return found;
        }
        Set<UUID> carried = new java.util.HashSet<>(carriedMakings(orderId));
        carried.retainAll(usage.printedBy(List.of(removed)));
        if (carried.isEmpty()) {
            return found;
        }
        for (String sku : new TreeSet<>(kept)) {
            if (!sku.equals(removed) && usage.printedBy(List.of(sku)).stream().anyMatch(carried::contains)) {
                found.add(sku);
            }
        }
        return found;
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public List<UUID> draftQuotesPrintingWith(Collection<UUID> setIds) {
        return usage.draftQuotesPrinting(usage.builtOn(setIds));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public Set<UUID> givenBackOn(UUID orderId, Collection<String> kept) {
        Set<UUID> found = new TreeSet<>();
        if (orderId == null) {
            return found;
        }
        Set<String> removed = new TreeSet<>(usage.skusOfOrder(orderId));
        removed.removeAll(kept);
        if (removed.isEmpty()) {
            return found;
        }
        Set<UUID> removedPrints = usage.printedBy(removed);
        Set<UUID> keptPrints = kept.isEmpty() ? Set.of() : usage.printedBy(kept);
        loaded(usage.setsCarryingFeeOf(orderId)).stream()
                .filter(s -> s.status() == PlateSetStatus.NOT_MADE && removedPrints.contains(s.id())
                        && !keptPrints.contains(s.id()))
                .forEach(s -> found.add(s.id()));
        return found;
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockForSupplement(UUID orderId, Collection<String> skus, Collection<UUID> sets,
                                  boolean plateFeeLines) {
        Set<UUID> more = new TreeSet<>(sets);
        if (orderId != null) {
            more.addAll(usage.setsCarryingFeeOf(orderId));
        }
        boolean involved = plateFeeLines || !more.isEmpty() || (orderId != null && usage.hasPlateFeeLine(orderId))
                || usage.printsWithMaking(skus);
        if (involved) {
            lockSkuSets(skus, more);
        }
    }

    /** The makings order {@code orderId} carries: a retired set never made is none any more. */
    private List<UUID> carriedMakings(UUID orderId) {
        return loaded(usage.setsCarryingFeeOf(orderId)).stream()
                .filter(s -> s.status() != PlateSetStatus.RETIRED || s.madeOn() != null).map(PlateSet::id).toList();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Locks: the order (the caller's), then the plate locks of {@code removed} and of the sets the order carries that
     * they print with, sorted, then those rows - the lock order of {@link #recordFees}. A making the order carries is
     * read again under them: a start that made the plates meanwhile wins (they were made for this order). A cancelled
     * carrier of another set of the family is settled first, as everywhere ({@link #settleCancelledCarriers}).</p>
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void giveBackRemoved(UUID orderId, Collection<String> removed, Collection<String> kept,
                                Collection<UUID> chargedAgain, String quoteNumber, UUID by) {
        Objects.requireNonNull(orderId, "orderId");
        if (removed.isEmpty()) {
            return;
        }
        Set<UUID> removedPrints = usage.printedBy(removed);
        List<UUID> carriedHere = usage.setsCarryingFeeOf(orderId).stream().filter(removedPrints::contains).toList();
        if (carriedHere.isEmpty()) {
            return;
        }
        SkuSets locked = lockSkuSets(removed, carriedHere);
        Instant now = clock.instant();
        Map<UUID, PlateSet> current = settleCancelledCarriers(locked.sets(), now);
        Set<UUID> keptPrints = usage.printedBy(kept);
        for (UUID setId : new TreeSet<>(carriedHere)) {
            PlateSet set = current.get(setId);
            if (set == null || set.feeState() != PlateFeeState.CARRIED || !orderId.equals(set.feeOrderId())
                    || keptPrints.contains(setId) || chargedAgain.contains(setId)
                    || (set.status() == PlateSetStatus.RETIRED && set.madeOn() == null)) {
                // carried by the order still printing it, paid by an added SKU's fee now (SOAT-CODE-14 M1), or no
                // making any more (retired never made)
                continue;
            }
            if (set.status() != PlateSetStatus.NOT_MADE) {
                String sku = new TreeSet<>(removed).stream()
                        .filter(s -> usage.printedBy(List.of(s)).contains(setId)).findFirst().orElse(null);
                throw platesMade(quoteNumber, sku, setId);
            }
            PlateSet next = set.feeReleased();
            save(next);
            record(set, next, PlateSetChangeAction.FEE_RELEASED, "Taken off the order by supplement " + quoteNumber,
                    null, by, now);
            current.put(next.id(), next);
            announce(next.id(), PlateMakingUnpaid.Cause.CARRIER_DROPPED, orderId, usage.ordersNeeding(next.id(),
                    orderId));
        }
    }

    /** 409 {@code QUOTE_SUPPLEMENT_PLATES_MADE}: the plates {@code sku}'s plate fee pays for are made (C6). */
    static BusinessException platesMade(String quoteNumber, String sku, UUID setId) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("sku", sku);
        if (setId != null) {
            details.put("plateSetId", setId);
        }
        return new BusinessException(ErrorCode.QUOTE_SUPPLEMENT_PLATES_MADE, ("Supplement %s: the plates the plate fee "
                + "of %s pays for are made already; the order keeps the fee").formatted(quoteNumber, sku), List.of(),
                details, "refusal.quote.supplementPlatesMade", quoteNumber, sku);
    }

    /**
     * QUYET-DINH-16-12 C5, SOAT-CODE-12 F5: among {@code locked} (sets this transaction holds the plate locks of), each
     * set not made whose fee order was cancelled gives the fee back - FEE_RELEASED, OWED again - before anything else
     * touches it, and the orders printing with it are told. The after-commit release ({@link #releaseFees}) does the
     * same and finds nothing left; whichever comes first writes it, once.
     *
     * @return the sets as they are now, by id (a new map)
     */
    private Map<UUID, PlateSet> settleCancelledCarriers(Map<UUID, PlateSet> locked, Instant now) {
        Map<UUID, PlateSet> current = new LinkedHashMap<>(locked);
        Set<UUID> cancelled = usage.cancelledOrders(locked.values().stream()
                .filter(s -> s.feeState() == PlateFeeState.CARRIED && s.status() == PlateSetStatus.NOT_MADE)
                .map(PlateSet::feeOrderId).collect(Collectors.toSet()));
        for (PlateSet set : locked.values()) {
            if (set.feeState() != PlateFeeState.CARRIED || set.status() != PlateSetStatus.NOT_MADE
                    || !cancelled.contains(set.feeOrderId())) {
                continue;
            }
            UUID cancelledOrderId = set.feeOrderId();
            PlateSet next = set.feeReleased();
            save(next);
            record(set, next, PlateSetChangeAction.FEE_RELEASED, null, null, null, now);
            current.put(next.id(), next);
            announce(next.id(), PlateMakingUnpaid.Cause.CARRIER_CANCELLED, cancelledOrderId,
                    usage.ordersNeeding(next.id(), cancelledOrderId));
        }
        return current;
    }

    /** Tells the Sales of {@code orders} and the Sales Managers that set {@code setId}'s making is owed (C5). */
    private void announce(UUID setId, PlateMakingUnpaid.Cause cause, UUID cancelledOrderId,
                          List<PlateUsageQuery.OrderNeedingSet> orders) {
        if (orders.isEmpty()) {
            return;
        }
        List<String> skus = usage.skusOf(List.of(setId)).getOrDefault(setId, List.of()).stream()
                .map(PlateUsageQuery.SkuRef::sku).sorted().toList();
        String cancelledNumber = cancelledOrderId == null ? null
                : references.orderNumbers(List.of(cancelledOrderId)).get(cancelledOrderId);
        events.publishEvent(new PlateMakingUnpaid(setId, skus, cause, cancelledOrderId, cancelledNumber,
                orders.stream().map(o -> new PlateMakingUnpaid.OrderRef(o.orderId(), o.orderNumber())).toList(),
                today()));
    }

    // ---- internals -------------------------------------------------------------------------------------------------

    private void makeOrMove(PlateSet set, UUID workshopId, LocalDate day, UUID productionOrderId, UUID by,
                            Instant now, Set<UUID> moved) {
        if (!moved.add(set.id()) || set.perRun() || set.status() == PlateSetStatus.RETIRED) {
            return;
        }
        if (set.status() == PlateSetStatus.NOT_MADE) {
            PlateSet made = set.made(workshopId, day);
            save(made);
            record(set, made, PlateSetChangeAction.MADE, null, productionOrderId, by, now);
        } else if (!workshopId.equals(set.holderWorkshopId())) {
            PlateSet transferred = set.transferredTo(workshopId);
            save(transferred);
            record(set, transferred, PlateSetChangeAction.TRANSFERRED, "Moved with the production order",
                    productionOrderId, by, now);
        }
    }

    /** The set a line prints with at {@code workshopId}, among the SKU's live sets. */
    private static PlateSet chooseAt(List<PlateSet> live, UUID workshopId, Map<UUID, PlateUsage> used) {
        return live.stream().filter(s -> !s.perRun() && workshopId.equals(s.holderWorkshopId())).findFirst()
                .or(() -> live.stream().filter(s -> s.status() == PlateSetStatus.NOT_MADE).findFirst())
                .or(() -> live.stream().filter(PlateSet::perRun).findFirst())
                .or(() -> live.stream().filter(s -> s.status() == PlateSetStatus.IN_USE)
                        .max(Comparator.comparing((PlateSet s) -> lastUse(s, used.get(s.id())),
                                Comparator.nullsFirst(Comparator.naturalOrder()))))
                .orElse(null);
    }

    /**
     * The parent SKU's set the choices build on: a usable one in use (the latest used), else the one not made, else
     * an expired one in use, else the live one made for every run, else the latest retired; null when it has none.
     */
    private static PlateSet primaryOf(List<PlateSet> parentSets, Map<UUID, PlateUsage> used, LocalDate today,
                                      Function<String, PlateLimits> limitsOf) {
        Comparator<PlateSet> latestUse = Comparator.comparing((PlateSet s) -> lastUse(s, used.get(s.id())),
                Comparator.nullsFirst(Comparator.naturalOrder()));
        List<PlateSet> kept = parentSets.stream().filter(s -> s.live() && !s.perRun()).toList();
        return kept.stream().filter(s -> s.status() == PlateSetStatus.IN_USE
                        && !s.expired(limitsOf.apply(s.methodCode()), used.get(s.id()), today)).max(latestUse)
                .or(() -> kept.stream().filter(s -> s.status() == PlateSetStatus.NOT_MADE).findFirst())
                .or(() -> kept.stream().filter(s -> s.status() == PlateSetStatus.IN_USE).max(latestUse))
                .or(() -> parentSets.stream().filter(s -> s.live() && s.perRun()).findFirst())
                .or(() -> parentSets.stream().max(Comparator.comparing(PlateSet::retiredAt,
                        Comparator.nullsFirst(Comparator.naturalOrder()))))
                .orElse(null);
    }

    private static LocalDate lastUse(PlateSet set, PlateUsage use) {
        return use != null && use.lastUsedOn() != null ? use.lastUsedOn() : set.madeOn();
    }

    /** The bases of the sets built on one among {@code loaded}, down the chain, by id. */
    private Map<UUID, PlateSet> basesOf(Collection<PlateSet> loaded) {
        List<UUID> baseIds = usage.basesOf(loaded.stream().filter(PlateSet::partial).map(PlateSet::id).toList())
                .values().stream().distinct().toList();
        return loaded(baseIds).stream().collect(Collectors.toMap(PlateSet::id, Function.identity()));
    }

    private static boolean holderDiffers(PlateSet set, UUID workshopId, Map<UUID, PlateSet> bases) {
        UUID keeper = keeperOf(set, bases);
        return keeper != null && !keeper.equals(workshopId);
    }

    private static UUID keeperOf(PlateSet set, Map<UUID, PlateSet> bases) {
        if (set.perRun()) {
            return null;
        }
        if (set.status() == PlateSetStatus.NOT_MADE && set.partial()) {
            PlateSet base = bases.get(set.baseSetId());
            return base == null || base.status() != PlateSetStatus.IN_USE ? null : base.holderWorkshopId();
        }
        return set.holderWorkshopId();
    }

    private void insert(PlateSet set, List<PlateUsageQuery.SkuRef> skus, String note, Instant now) {
        insert(set, skus, note, now, null, null);
    }

    /** With the quote or order a company-borne remake of expired plates is borne for (SOAT-CODE-12 F3). */
    @SuppressWarnings("java:S107") // the set, its SKUs, and what its birth row records
    private void insert(PlateSet set, List<PlateUsageQuery.SkuRef> skus, String note, Instant now,
                        UUID borneForQuoteId, UUID borneForOrderId) {
        PlateSetJpaEntity row = new PlateSetJpaEntity(set.id(), set.methodCode(), set.perRun() ? "PER_RUN"
                : "REUSABLE", set.plateCount(), set.cause().name(), set.companyBorne(), set.originSnapshotId(),
                set.basedOnSetId(), set.baseSetId(), note, set.enteredBy(), set.enteredAt());
        row.bearFor(borneForQuoteId, borneForOrderId);
        apply(row, set);
        sets.saveAndFlush(row);
        skus.forEach(s -> usage.addSku(set.id(), s.customerSkuId(), s.sku()));
        changes.save(new PlateSetChangeJpaEntity(Identifiers.newId(), set.id(), PlateSetChangeAction.CREATED.name(),
                null, set.cost(), null, null, null, null, null, null, note, null, set.enteredBy(), now));
        if (set.waitsForPrice()) {
            // Nothing is refused for it: the Sales Managers are told the method has no price while a set waits for one.
            events.publishEvent(new PlatePriceMissing(set.methodCode(), printMethods.methodByCode(set.methodCode())
                    .map(PrintMethodSummary::name).orElse(set.methodCode()), pricing.lastChangeOf(set.methodCode())));
        }
    }

    private void save(PlateSet set) {
        PlateSetJpaEntity row = sets.findById(set.id()).orElseThrow();
        apply(row, set);
        sets.flush();
    }

    private static void apply(PlateSetJpaEntity row, PlateSet set) {
        row.apply(set.status().name(), set.cost(), set.unitPrice(), set.feeOrderId(), set.feeState().name(),
                set.holderWorkshopId(), set.madeOn(),
                set.extendedUntil(), set.extendedUnits(), set.retiredKind() == null ? null : set.retiredKind().name(),
                set.retiredReason(), set.retiredBy(), set.retiredAt());
    }

    private void record(PlateSet before, PlateSet after, PlateSetChangeAction action, String note,
                        UUID productionOrderId, UUID by, Instant at) {
        boolean cost = action == PlateSetChangeAction.COST_CORRECTED;
        boolean holder = action == PlateSetChangeAction.MADE || action == PlateSetChangeAction.TRANSFERRED;
        boolean extension = action == PlateSetChangeAction.EXTENDED;
        changes.save(new PlateSetChangeJpaEntity(Identifiers.newId(), after.id(), action.name(),
                cost ? before.cost() : null, cost ? after.cost() : null,
                holder ? before.holderWorkshopId() : null, holder ? after.holderWorkshopId() : null,
                extension ? before.extendedUntil() : null, extension ? after.extendedUntil() : null,
                extension ? before.extendedUnits() : null, extension ? after.extendedUnits() : null,
                note, productionOrderId, by, at));
        changes.flush();
    }

    /** Locks one set for a move from the screen: its SKUs' advisory locks, then its row, at the version read. */
    private PlateSet lockOne(UUID id, long version) {
        List<String> skus = usage.skusOf(List.of(id)).getOrDefault(id, List.of()).stream()
                .map(PlateUsageQuery.SkuRef::sku).toList();
        lockSkus(skus);
        PlateSetJpaEntity row = locks.findByIdForUpdate(id).orElseThrow(() -> notFound(id));
        requireVersion(row.getVersion(), version);
        return toDomain(row);
    }

    /**
     * Locks set {@code id}, the live PARTIAL sets built on it and, with {@code withBase}, its own base: every SKU of
     * them, sorted, then the rows in id order (owner decision D3: a remake or a full set moves those PARTIAL sets onto
     * the new set). What is built on the set is read again once the locks are held - a PARTIAL set changes base only
     * under the locks of its SKUs - and a SKU that only then joins is locked too, as {@link #lockLineSets} does. Empty
     * when there is no such set.
     */
    private Map<UUID, PlateSet> lockFamily(UUID id, boolean withBase) {
        Set<String> held = new TreeSet<>();
        while (true) {
            Set<UUID> ids = new TreeSet<>(List.of(id));
            if (withBase) {
                ids.addAll(usage.basesOf(List.of(id)).values());
            }
            usage.livePartialsOn(List.of(id)).values().forEach(ids::addAll);
            Set<String> skus = new TreeSet<>();
            usage.skusOf(ids).values().forEach(list -> list.forEach(ref -> skus.add(ref.sku())));
            skus.removeAll(held);
            if (skus.isEmpty()) {
                return lockRows(ids);
            }
            lockSkus(skus);
            held.addAll(skus);
        }
    }

    /**
     * Every live PARTIAL set among {@code locked} built on {@code oldBaseId} prints with {@code newBase} from now on,
     * with its BASE_ADOPTED history row (owner decision D3; {@code tg_plate_set_base_adopted}). A PARTIAL set never
     * shares a SKU with its base ({@code tg_plate_set_sku_not_on_base}), so the remade base NOT_MADE and a PARTIAL set
     * NOT_MADE never count as two sets not made of one SKU.
     */
    private void adoptPartials(UUID oldBaseId, PlateSet newBase, Map<UUID, PlateSet> locked, UUID by, Instant now) {
        for (PlateSet partial : locked.values()) {
            if (!partial.partial() || !partial.live() || !oldBaseId.equals(partial.baseSetId())) {
                continue;
            }
            PlateSet next = partial.baseAdopted(newBase);
            Map<UUID, List<PlateUsageQuery.SkuRef>> skus = usage.skusOf(List.of(partial.id(), newBase.id()));
            Set<String> own = new HashSet<>();
            skus.getOrDefault(partial.id(), List.of()).forEach(ref -> own.add(ref.sku()));
            if (skus.getOrDefault(newBase.id(), List.of()).stream().anyMatch(ref -> own.contains(ref.sku()))) {
                throw new IllegalStateException("PARTIAL set " + partial.id() + " shares a SKU with its base");
            }
            PlateSetJpaEntity row = sets.findById(partial.id()).orElseThrow();
            row.adoptBase(next.baseSetId());
            sets.flush();
            record(partial, next, PlateSetChangeAction.BASE_ADOPTED, "Base " + oldBaseId + " made again as "
                    + newBase.id(), null, by, now);
        }
    }

    /** The plates of a revision's full set: what its approved design confirms, else as many as its base has. */
    private int fullPlateCount(PlateSet partial, PlateSet base) {
        return fullPlateCount(partial, base, partial.originSnapshotId() == null ? null
                : designPrints.ofSnapshots(List.of(partial.originSnapshotId())).get(partial.originSnapshotId()));
    }

    /** @param print the print of the revision's approved design; null when it has none */
    private static int fullPlateCount(PlateSet partial, PlateSet base, DesignPrint print) {
        int plates = print != null && print.plateCount() > 0 ? print.plateCount() : base.plateCount();
        return Math.min(Math.max(plates, partial.plateCount()), PlateSet.MAX_PLATES);
    }

    private static BusinessException fullSetRefused(PlateSet set, PlateSet base, PlateSetCause cause, String reason,
                                                    String what) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reason", reason);
        details.put("plateSetId", set.id());
        details.put("status", set.status().name());
        details.put("cause", cause.name());
        if (base != null) {
            details.put("basePlateSetId", base.id());
            details.put("baseStatus", base.status().name());
            if (base.retiredKind() != null) {
                details.put("baseRetiredKind", base.retiredKind().name());
            }
        }
        return new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "Plate set " + set.id() + " " + what,
                List.of(), details);
    }

    /**
     * A set built on a base retired or expired - anywhere down the chain - prints nothing: neither reused nor built on
     * (PlateOptions; SOAT-CODE-9 #8: an expired base cannot print either, until extended or made again).
     */
    /**
     * Package visible for {@link CustomerPlateKeep} (SOAT-CODE-9 #7): a set whose base cannot print keeps no plates a
     * customer may count on.
     */
    boolean baseUnusable(PlateSet set) {
        return baseUnusable(set, limits(), today());
    }

    private boolean baseUnusable(PlateSet set, Function<String, PlateLimits> limitsOf, LocalDate today) {
        if (!set.partial()) {
            return false;
        }
        Map<UUID, PlateSet> bases = basesOf(List.of(set));
        Map<UUID, PlateUsage> used = usage.usage(bases.keySet());
        return printingWith(set, bases).stream().skip(1).anyMatch(b -> !b.live()
                || b.expired(limitsOf.apply(b.methodCode()), used.get(b.id()), today));
    }

    /** Locks sets: every SKU's advisory lock, sorted, then the rows in id order. */
    private Map<UUID, PlateSet> lockSets(Collection<UUID> ids) {
        Set<String> skus = new TreeSet<>();
        usage.skusOf(ids).values().forEach(list -> list.forEach(s -> skus.add(s.sku())));
        lockSkus(skus);
        return lockRows(ids);
    }

    private Map<UUID, PlateSet> lockRows(Collection<UUID> ids) {
        return locks.findAllByIdForUpdate(new TreeSet<>(ids)).stream().map(PlateSetService::toDomain)
                .collect(Collectors.toMap(PlateSet::id, Function.identity(), (a, b) -> a, LinkedHashMap::new));
    }

    /**
     * A production order's lines, read as stored, with every set they print with or could print with - the sets of
     * their SKUs, and the bases of the PARTIAL ones - locked: the SKUs' advisory locks, sorted, then the rows. The
     * lines are read again once the locks are held, since a remake or a retirement may have moved a line meanwhile; a
     * SKU that only then joins (a set it moved to is shared with another SKU) is locked too and the lines read again.
     */
    private LineSets lockLineSets(UUID productionOrderId) {
        Set<String> held = new TreeSet<>();
        while (true) {
            List<PlateUsageQuery.LineRef> lines = usage.linesOf(productionOrderId);
            Set<String> lineSkus = new TreeSet<>();
            lines.forEach(l -> lineSkus.add(l.sku()));
            Map<String, List<UUID>> bySku = usage.setsOfSkus(lineSkus);
            Set<UUID> touched = new TreeSet<>();
            bySku.values().forEach(touched::addAll);
            lines.forEach(l -> touched.add(l.plateSetId()));
            touched.addAll(usage.basesOf(touched).values());
            Set<String> skus = new TreeSet<>(lineSkus);
            usage.skusOf(touched).values().forEach(list -> list.forEach(ref -> skus.add(ref.sku())));
            skus.removeAll(held);
            if (skus.isEmpty()) {
                return new LineSets(lines, lockRows(touched), bySku);
            }
            lockSkus(skus);
            held.addAll(skus);
        }
    }

    /**
     * Every set {@code skus} print with - their sets, retired ones included, and the bases of those - and the sets of
     * {@code more}, locked as {@link #lockLineSets} locks them: the SKUs' advisory locks, sorted, then the rows; a SKU
     * that only joins once the first locks are held is locked too and the sets read again.
     */
    private SkuSets lockSkuSets(Collection<String> skus, Collection<UUID> more) {
        Set<String> held = new TreeSet<>();
        while (true) {
            Map<String, List<UUID>> bySku = usage.setsOfSkus(skus);
            Set<UUID> touched = new TreeSet<>(more);
            bySku.values().forEach(touched::addAll);
            touched.addAll(usage.basesOf(touched).values());
            Set<String> wanted = new TreeSet<>(skus);
            usage.skusOf(touched).values().forEach(list -> list.forEach(ref -> wanted.add(ref.sku())));
            wanted.removeAll(held);
            if (wanted.isEmpty()) {
                return new SkuSets(lockRows(touched), bySku);
            }
            lockSkus(wanted);
            held.addAll(wanted);
        }
    }

    /** The sets {@link #lockSkuSets} locked, by id, and the sets of each SKU asked for. */
    private record SkuSets(Map<UUID, PlateSet> sets, Map<String, List<UUID>> bySku) {
    }

    /** A production order's lines and the sets {@link #lockLineSets} locked, by id. */
    private record LineSets(List<PlateUsageQuery.LineRef> lines, Map<UUID, PlateSet> sets,
                            Map<String, List<UUID>> bySku) {

        /** The live sets of {@code sku}. */
        List<PlateSet> liveOf(String sku) {
            return bySku.getOrDefault(sku, List.of()).stream().map(sets::get).filter(Objects::nonNull)
                    .filter(PlateSet::live).toList();
        }
    }

    /**
     * The plates a line printing with {@code set} uses: the set, and for a set built on a base that base's too, down
     * the chain (SOAT-CODE-9 #2; {@code ordering.plate_set_printing}).
     */
    private static List<PlateSet> printingWith(PlateSet set, Map<UUID, PlateSet> sets) {
        List<PlateSet> chain = new ArrayList<>(List.of(set));
        Set<UUID> seen = new HashSet<>(List.of(set.id()));
        for (PlateSet at = set; at.partial() && seen.add(at.baseSetId()); ) {
            PlateSet base = sets.get(at.baseSetId());
            if (base == null) {
                break;
            }
            chain.add(base);
            at = base;
        }
        return chain;
    }

    /**
     * A line prints with plates that exist: its set is not retired, nor - for a PARTIAL set, which prints with its
     * base's other plates - its base (SOAT-CODE-2 #1, Unconfirmed "PARTIAL set whose base was retired"). Stated again
     * by {@code tg_production_order_plates_live} at sending and {@code tg_production_order_plates_made} at the start.
     */
    private static void requireLive(String sku, PlateSet set, Map<UUID, PlateSet> sets) {
        for (PlateSet printing : printingWith(set, sets)) {
            if (printing.status() == PlateSetStatus.RETIRED) {
                throw refused(sku, set, printing, false);
            }
        }
    }

    private static BusinessException refused(String sku, PlateSet set, PlateSet printing, boolean expired) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("sku", sku);
        details.put("plateSetId", set.id());
        details.put("status", printing.status().name());
        details.put("expired", expired);
        if (!printing.id().equals(set.id())) {
            details.put("basePlateSetId", printing.id());
        }
        return new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "SKU " + sku + " prints with plate set "
                + printing.id() + ", which is " + (expired ? "expired: extend it or make it again"
                : "retired: make it again"), List.of(), details);
    }

    /**
     * Refuses to make or move {@code printing} (a line's set, or a PARTIAL set's base) at {@code workshopId} when
     * another SKU printing with it already has a live set kept there: the commit would refuse it as two live sets at
     * one keeper (tg_plate_set_sku_unique_live) and the coordinator chooses new plates there instead.
     */
    private void requireNoClash(String sku, PlateSet set, PlateSet printing, UUID workshopId) {
        boolean keeperChanges = !printing.perRun() && (printing.status() == PlateSetStatus.NOT_MADE
                || (printing.status() == PlateSetStatus.IN_USE && !workshopId.equals(printing.holderWorkshopId())));
        PlateSet clash = keeperChanges ? keptThereAlready(printing, workshopId) : null;
        if (clash != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("sku", sku);
            details.put("plateSetId", set.id());
            details.put("status", printing.status().name());
            details.put("clashPlateSetId", clash.id());
            throw new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "Plate set " + printing.id() + " cannot "
                    + "be kept by workshop " + workshopId + ": a SKU of it has set " + clash.id() + " there",
                    List.of(), details);
        }
    }

    /**
     * Another live set kept by {@code workshopId} of a SKU printing with {@code set}, or null. Read under the SKUs'
     * plate locks the caller holds (every writer of a set takes the locks of all its SKUs).
     */
    private PlateSet keptThereAlready(PlateSet set, UUID workshopId) {
        List<String> skus = usage.skusOf(List.of(set.id())).getOrDefault(set.id(), List.of()).stream()
                .map(PlateUsageQuery.SkuRef::sku).toList();
        Set<UUID> others = new TreeSet<>();
        usage.setsOfSkus(skus).values().forEach(others::addAll);
        others.remove(set.id());
        return loaded(new ArrayList<>(others)).stream()
                .filter(o -> o.live() && workshopId.equals(o.holderWorkshopId())).findFirst().orElse(null);
    }

    /**
     * The lines of production orders not yet in production that print with retired set {@code setId} print with
     * another live set of their SKU, chosen at their order's workshop as {@link #assign} chooses; a line whose SKU has
     * none keeps the retired set. Under the plate locks of the set's SKUs (a line's SKU is one of them), which every
     * writer of those SKUs' sets takes.
     */
    private void healLinesOf(UUID setId) {
        List<PlateUsageQuery.OpenLine> open = usage.openLinesOf(setId);
        if (open.isEmpty()) {
            return;
        }
        Map<String, List<UUID>> bySku = usage.setsOfSkus(open.stream().map(PlateUsageQuery.OpenLine::sku)
                .collect(Collectors.toCollection(TreeSet::new)));
        Set<UUID> all = new TreeSet<>();
        bySku.values().forEach(all::addAll);
        Map<UUID, PlateSet> byId = loaded(new ArrayList<>(all)).stream()
                .collect(Collectors.toMap(PlateSet::id, Function.identity()));
        Map<UUID, PlateUsage> used = usage.usage(byId.keySet());
        for (PlateUsageQuery.OpenLine line : open) {
            List<PlateSet> live = bySku.getOrDefault(line.sku(), List.of()).stream().map(byId::get)
                    .filter(Objects::nonNull).filter(PlateSet::live).toList();
            PlateSet chosen = chooseAt(live, line.workshopId(), used);
            if (chosen != null) {
                usage.pointLine(line.lineId(), chosen.id());
            }
        }
    }

    /** Taken off sale for good: only OBSOLETE ends a SKU's plates; a BLOCKED SKU may be sold again. */
    private static boolean ended(CustomerSku sku) {
        return "OBSOLETE".equals(sku.status());
    }

    private void lockSkus(Collection<String> skus) {
        new TreeSet<>(skus).forEach(sku -> sets.lockKey("plate-set:" + sku));
    }

    private List<PlateSet> loaded(List<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<UUID, PlateSet> byId = sets.findAllById(ids).stream().map(PlateSetService::toDomain)
                .collect(Collectors.toMap(PlateSet::id, Function.identity()));
        return ids.stream().map(byId::get).filter(Objects::nonNull).toList();
    }

    /** {@code limitsOf}: the methods' limits, each read once per call (SOAT-CODE-2 #10). */
    private List<PlateSetView> views(List<PlateSet> loaded, boolean detail, Function<String, PlateLimits> limitsOf) {
        List<UUID> ids = ids(loaded);
        Map<UUID, List<PlateUsageQuery.SkuRef>> skus = usage.skusOf(ids);
        Map<UUID, PlateUsage> used = usage.usage(ids);
        Map<UUID, List<PlateSetChangeJpaEntity>> history = new HashMap<>();
        Set<UUID> workshopIds = new HashSet<>();
        Set<UUID> people = new HashSet<>();
        loaded.forEach(s -> {
            workshopIds.add(s.holderWorkshopId());
            people.add(s.enteredBy());
            people.add(s.retiredBy());
        });
        if (detail) {
            for (UUID id : ids) {
                List<PlateSetChangeJpaEntity> rows = changes.findBySet(id);
                history.put(id, rows);
                rows.forEach(c -> {
                    workshopIds.add(c.getHolderBefore());
                    workshopIds.add(c.getHolderAfter());
                    people.add(c.getChangedBy());
                });
            }
        }
        // D3: the base each PARTIAL set prints with, whether it was made again, and what is built on each set.
        Map<UUID, PlateSet> bases = basesOf(loaded);
        Map<UUID, PlateUsage> baseUse = usage.usage(bases.keySet());
        Set<UUID> retiredBases = bases.keySet();
        Map<UUID, UUID> remakes = usage.remakesOf(retiredBases);
        Map<UUID, List<UUID>> partials = usage.livePartialsOn(ids);
        Map<UUID, Workshop> keepers = workshopsOf(workshopIds);
        Map<UUID, WarehouseDirectory.Warehouse> places = keepers.isEmpty() ? Map.of() : warehouses.findAll(keepers.values()
                .stream().map(Workshop::warehouseId).collect(Collectors.toSet()));
        people.remove(null);
        Map<UUID, String> names = people.isEmpty() ? new HashMap<>() : new HashMap<>(identity.displayNames(people));
        LocalDate today = today();
        Set<UUID> remade = usage.remadeOf(ids);
        Map<UUID, PlateUsageQuery.BorneFor> borneFor = usage.borneFor(ids);
        Map<UUID, BaseView> baseViews = new HashMap<>();
        loaded.forEach(s -> baseViews.put(s.id(), baseView(s, bases.get(s.baseSetId()), remakes,
                remade.contains(s.id()), limitsOf, baseUse, today)));
        Map<UUID, RemakePriceView> remakePrices = remakePrices(loaded, skus, bases, baseViews, remade, used, limitsOf,
                today);
        List<PlateSetView> views = new ArrayList<>();
        for (PlateSet s : loaded) {
            PlateLimits limits = limitsOf.apply(s.methodCode());
            PlateUsage use = used.get(s.id());
            BaseView base = baseViews.get(s.id());
            RetiredView retired = s.retiredKind() == null ? null : new RetiredView(s.retiredKind(),
                    s.retiredReason(), s.retiredBy(), names.get(s.retiredBy()), s.retiredAt());
            List<HistoryView> lines = detail ? history.get(s.id()).stream().map(c -> new HistoryView(
                    PlateSetChangeAction.valueOf(c.getAction()), c.getCostBefore(), c.getCostAfter(),
                    c.getHolderBefore(), nameOf(keepers.get(c.getHolderBefore())), c.getHolderAfter(),
                    nameOf(keepers.get(c.getHolderAfter())), c.getExtendedUntilBefore(), c.getExtendedUntilAfter(),
                    c.getExtendedUnitsBefore(), c.getExtendedUnitsAfter(), c.getNote(), c.getProductionOrderId(),
                    c.getChangedBy(), names.get(c.getChangedBy()), c.getChangedAt())).toList() : null;
            List<ProductionOrderUseView> uses = detail ? usage.usesOf(s.id()).stream()
                    .map(u -> new ProductionOrderUseView(u.productionOrderId(), u.code(), u.status(),
                            u.productionStartedAt(), u.sku(), u.plateSetId(), u.unitsPrinted())).toList() : null;
            Workshop keeper = keepers.get(s.holderWorkshopId());
            WarehouseDirectory.Warehouse place = keeper == null ? null : places.get(keeper.warehouseId());
            views.add(new PlateSetView(s.id(), skus.getOrDefault(s.id(), List.of()).stream()
                    .map(r -> new SkuView(r.customerSkuId(), r.sku())).toList(), s.methodCode(),
                    s.perRun() ? PrintMethodSummary.PER_RUN : PrintMethodSummary.REUSABLE, s.plateCount(), s.cost(),
                    s.unitPrice(), s.cause(), s.companyBorne(), s.status(), s.expired(limits, use, today),
                    s.holderWorkshopId(),
                    nameOf(keeper), place == null ? null : place.id(), place == null ? null : place.name(), s.madeOn(),
                    use.lastUsedOn(), use.unitsPrinted(),
                    s.keepUntil(limits, use), s.extendedUntil(), s.extendedUnits(), retired, s.feeOrderId(),
                    s.feeState(), borneFor.getOrDefault(s.id(), PlateUsageQuery.BorneFor.NONE).quoteId(),
                    borneFor.getOrDefault(s.id(), PlateUsageQuery.BorneFor.NONE).orderId(), s.basedOnSetId(), s.baseSetId(), s.originSnapshotId(), s.note(), s.enteredBy(), names.get(s.enteredBy()),
                    s.enteredAt(), s.version(), lines, uses, remakePrices.get(s.id()), base,
                    partials.getOrDefault(s.id(), List.of())));
        }
        return views;
    }

    /**
     * The base of set {@code set} as its view shows it; null for a set built on none. {@code missing}: retired, or
     * expired (SOAT-CODE-9 #5) - the revision's production orders are not sent; a full set may then be made, REMAKE_WORN
     * only for an expired base (the end of storage is the customer's). A PARTIAL set retired for its own plates and not
     * made again may be given a full set too, its payer by its own retirement (SOAT-CODE-12 F7).
     */
    @SuppressWarnings("java:S107")
    private static BaseView baseView(PlateSet set, PlateSet base, Map<UUID, UUID> remakes, boolean remadeSelf,
                                     Function<String, PlateLimits> limitsOf, Map<UUID, PlateUsage> baseUse,
                                     LocalDate today) {
        if (!set.partial() || base == null) {
            return null;
        }
        boolean expired = base.expired(limitsOf.apply(base.methodCode()), baseUse.get(base.id()), today);
        boolean missing = !base.live() || expired;
        List<PlateSetCause> fullSetCauses;
        if (!set.live()) {
            fullSetCauses = remadeSelf || !set.retiredKind().byPerson() ? List.of() : set.retiredKind().fullSetCauses();
        } else {
            fullSetCauses = !missing || remakes.containsKey(base.id()) ? List.of()
                    : base.live() ? List.of(PlateSetCause.REMAKE_WORN) : base.retiredKind().fullSetCauses();
        }
        return new BaseView(base.id(), base.cause(), base.status(), expired, base.retiredKind(), missing,
                fullSetCauses);
    }

    /**
     * What making each set again would cost now: a set to be made again (expired, worn, workshop-damaged) its own
     * plates, and none once it was made again (SOAT-CODE-5 F4); a PARTIAL set that may be given a full set (D3) the
     * plates of that full set. At the list's price, as {@link #remake} and {@link #fullSet} will price it. The prints and
     * the prices are read once for all the sets.
     */
    @SuppressWarnings("java:S107") // what views already read of the sets
    private Map<UUID, RemakePriceView> remakePrices(List<PlateSet> loaded, Map<UUID, List<PlateUsageQuery.SkuRef>> skus,
                                                    Map<UUID, PlateSet> bases, Map<UUID, BaseView> baseViews,
                                                    Set<UUID> remade, Map<UUID, PlateUsage> used,
                                                    Function<String, PlateLimits> limitsOf, LocalDate today) {
        List<PlateSet> again = new ArrayList<>();
        List<PlateSet> full = new ArrayList<>();
        for (PlateSet s : loaded) {
            BaseView base = baseViews.get(s.id());
            if (s.perRun()) {
                continue;
            }
            if (!remade.contains(s.id()) && (s.retiredKind() == PlateRetiredKind.WORN
                    || s.retiredKind() == PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP
                    || s.expired(limitsOf.apply(s.methodCode()), used.get(s.id()), today))) {
                again.add(s);
            } else if (base != null && !base.fullSetCauses().isEmpty()) {
                full.add(s);
            }
        }
        if (again.isEmpty() && full.isEmpty()) {
            return Map.of();
        }
        Set<UUID> snapshots = full.stream().map(PlateSet::originSnapshotId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, DesignPrint> prints = snapshots.isEmpty() ? Map.of() : designPrints.ofSnapshots(snapshots);
        Map<UUID, Integer> plates = new LinkedHashMap<>();
        again.forEach(s -> plates.put(s.id(), s.plateCount()));
        full.forEach(s -> plates.put(s.id(), fullPlateCount(s, bases.get(s.baseSetId()),
                s.originSnapshotId() == null ? null : prints.get(s.originSnapshotId()))));
        List<PlateSet> asked = loaded.stream().filter(s -> plates.containsKey(s.id())).toList();
        Map<String, PlatePriceList> lists = pricing.listsOf(asked.stream().map(PlateSet::methodCode)
                .collect(Collectors.toSet()));
        Map<UUID, List<String>> codes = new HashMap<>();
        asked.forEach(s -> codes.put(s.id(), skus.getOrDefault(s.id(), List.of()).stream()
                .map(PlateUsageQuery.SkuRef::sku).toList()));
        Map<UUID, UUID> types = pricing.typesOf(codes);
        Map<UUID, RemakePriceView> priced = new HashMap<>();
        asked.forEach(s -> {
            BigDecimal unit = lists.get(s.methodCode()).unitPriceOf(types.get(s.id()));
            int count = plates.get(s.id());
            priced.put(s.id(), new RemakePriceView(count, unit, PlatePrice.amount(unit, count)));
        });
        return priced;
    }

    /** The workshops of {@code ids}, nulls left out; a HashMap: a set kept by nobody looks its keeper up by a null id. */
    private Map<UUID, Workshop> workshopsOf(Collection<UUID> ids) {
        List<UUID> known = ids.stream().filter(Objects::nonNull).distinct().toList();
        return known.isEmpty() ? new HashMap<>() : new HashMap<>(workshops.findAll(known));
    }

    private static String nameOf(Workshop workshop) {
        return workshop == null ? null : workshop.name();
    }

    /**
     * The method's limits as they are now; a method gone from the configuration keeps its plates until worn. Package
     * visible for the readers of the keep-until day beside this service (B3.4), so they judge with the same limits.
     */
    PlateLimits limitsOf(String methodCode) {
        return printMethods.methodByCode(methodCode)
                .map(m -> m.platesPerRun() ? new PlateLimits(true, null, null)
                        : new PlateLimits(false, m.plateIdleMonths(), m.plateLifeUnits()))
                .orElse(PlateLimits.UNLIMITED);
    }

    /** {@link #limitsOf}, each method read once for the rest of the call (SOAT-CODE-2 #10). */
    private Function<String, PlateLimits> limits() {
        Map<String, PlateLimits> read = new HashMap<>();
        return code -> read.computeIfAbsent(code, this::limitsOf);
    }

    private LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }

    static PlateSet toDomain(PlateSetJpaEntity row) {
        return new PlateSet(row.getId(), row.getMethodCode(), "PER_RUN".equals(row.getPlateReuse()),
                row.getPlateCount(), row.getCost(), row.getUnitPrice(), PlateSetCause.valueOf(row.getCause()),
                row.isCompanyBorne(),
                row.getFeeOrderId(), PlateFeeState.valueOf(row.getFeeState()), row.getOriginSnapshotId(),
                row.getBasedOnSetId(), row.getBaseSetId(),
                PlateSetStatus.valueOf(row.getStatus()), row.getHolderWorkshopId(), row.getMadeOn(),
                row.getExtendedUntil(), row.getExtendedUnits(),
                row.getRetiredKind() == null ? null : PlateRetiredKind.valueOf(row.getRetiredKind()),
                row.getRetiredReason(), row.getRetiredBy(), row.getRetiredAt(), row.getNote(), row.getEnteredBy(),
                row.getEnteredAt(), row.getVersion());
    }

    private static List<UUID> ids(Collection<PlateSet> loaded) {
        return loaded.stream().map(PlateSet::id).toList();
    }

    private static PlateSets.Choice spi(PlateChoice choice) {
        return PlateSets.Choice.valueOf(choice.name());
    }

    private static void requireVersion(long stored, long sent) {
        if (stored != sent) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "The plate set changed meanwhile (version " + stored
                    + ", not " + sent + ")");
        }
    }

    private static String requireText(String text, String field) {
        if (text == null || text.isBlank()) {
            throw invalid(field, "NotBlank", "The " + field + " is required");
        }
        String stripped = text.strip();
        if (stripped.length() > PlateSet.MAX_TEXT) {
            throw invalid(field, "Size", "The " + field + " is at most 500 characters");
        }
        return stripped;
    }

    private static BusinessException invalid(String field, String code, String reason) {
        return new BusinessException(ErrorCode.PLATE_SET_INVALID, reason, List.of(new FieldError(field, reason, code)));
    }

    private static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.PLATE_SET_NOT_FOUND, "Plate set " + id + " not found");
    }
}
