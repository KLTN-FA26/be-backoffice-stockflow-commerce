package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.CostBands;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.MarginLayer;
import com.stockflow.order.internal.domain.MarginPair;
import com.stockflow.order.internal.domain.MarginPolicy;
import com.stockflow.order.internal.domain.PriceZone;
import com.stockflow.order.internal.domain.PricingPolicy;
import com.stockflow.order.internal.domain.QuotePriceApprovalBand;
import com.stockflow.order.internal.domain.SkuMarginBand;
import com.stockflow.order.internal.entity.MarginPolicyChangeJpaEntity;
import com.stockflow.order.internal.entity.MarginPolicyProductTypeJpaEntity;
import com.stockflow.order.internal.entity.PricingPolicyJpaEntity;
import com.stockflow.order.internal.entity.SkuCostSheetJpaEntity;
import com.stockflow.order.internal.entity.SkuMarginOverrideJpaEntity;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.DraftQuoteTiers;
import com.stockflow.order.internal.repository.MarginPolicyChangeJpaRepository;
import com.stockflow.order.internal.repository.MarginPolicyProductTypeJpaRepository;
import com.stockflow.order.internal.repository.PricingPolicyJpaRepository;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.order.internal.repository.SkuMarginOverrideJpaRepository;
import com.stockflow.product.api.PrintProductTypeSummary;
import com.stockflow.product.api.PrintProductTypes;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The margin policy (ADR-0021; KE-HOACH 3.3, 3.10 d/e; THIET-KE k.1b): the Sales Manager sets the company's pair and
 * the settings (layer a), a pair per print product type (layer b) and a band on a cost sheet in force (layer c); every
 * change is logged with who, when, before and after (BR-Q07). A change applies at once to every DRAFT quote not yet
 * sent for review; the impact preview measures it first and writes nothing.
 *
 * <p>Locks (KE-HOACH 5.2): layer (a) the policy row {@code FOR UPDATE}, then its version; layer (b) the type's row
 * {@code FOR UPDATE}, then its version (a first pair races on {@code uk_margin_policy_product_type}); layer (c) the
 * cost sheet {@code FOR UPDATE}, then its band {@code FOR UPDATE}, then the band's version.</p>
 */
@Service
public class MarginPolicyService {

    /** At most this many quotes are listed by the impact preview; the counts cover them all. */
    public static final int IMPACT_QUOTES_SHOWN = 50;

    public record DefaultView(BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent, int suggestedPriceStep,
                              int costValidityDays, int costExpiryNoticeDays, LocalTime costDigestTime,
                              int costRequestDueHours, int priceReviewDueHours, long version, UUID updatedBy,
                              String updatedByName, Instant updatedAt) {
    }

    public record TypePairView(BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent, long version) {
    }

    /** A print product type and its pair; {@code pair} null: the type follows the company's. */
    public record ProductTypeView(UUID printProductTypeId, String code, String name, String shape, String status,
                                  TypePairView pair) {
    }

    public record PolicyView(DefaultView defaults, List<ProductTypeView> productTypes) {
    }

    /** A save of layer (a); every field required, {@code note} optional. */
    public record UpdateDefaultCommand(long version, BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent,
                                       int suggestedPriceStep, int costValidityDays, int costExpiryNoticeDays,
                                       LocalTime costDigestTime, int costRequestDueHours, int priceReviewDueHours,
                                       String note) {
    }

    /**
     * A save of a SKU band (layer c). With {@code keptFromOverrideId} the band of the sheet this one replaced is
     * copied and the pairs given are not read; otherwise the pair is required.
     */
    public record PutOverrideCommand(Long version, BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent,
                                     Map<Integer, MarginPair> breaks, String reason, UUID keptFromOverrideId) {
    }

    /** One logged change, named for the screen. */
    public record ChangeView(UUID id, MarginLayer layer, UUID printProductTypeId, String printProductTypeName,
                             UUID costSheetId, String sku, Integer minCartons, String field, BigDecimal minBefore,
                             BigDecimal targetBefore, BigDecimal minAfter, BigDecimal targetAfter,
                             Integer valueBefore, Integer valueAfter, String note, UUID quotePriceReviewId,
                             UUID changedBy, String changedByName, Instant changedAt) {
    }

    /** An unsaved change to measure: the layer, its key (type id, cost sheet id; none for the default), the values. */
    public record ImpactCommand(MarginLayer layer, UUID key, BigDecimal minMarkupPercent,
                                BigDecimal targetMarkupPercent, Map<Integer, MarginPair> breaks,
                                Integer suggestedPriceStep) {
    }

    /** A tier whose zone the change moves. */
    public record ImpactTier(String sku, int cartons, BigDecimal unitPrice, PriceZone zoneBefore, PriceZone zoneAfter,
                             BigDecimal floorBefore, BigDecimal floorAfter, BigDecimal suggestedBefore,
                             BigDecimal suggestedAfter) {
    }

    public record ImpactQuote(UUID quoteId, String quoteNumber, String customerName, String salesName,
                              List<ImpactTier> tiers) {
    }

    /**
     * What the change would do to the drafts: how many DRAFT quotes not sent for review it measures, the tiers newly
     * below the floor, no longer below it, newly below the suggested price, and up to {@value #IMPACT_QUOTES_SHOWN}
     * quotes with the tiers it moves.
     */
    public record ImpactView(int draftQuotes, int tiersNewlyBelowFloor, int tiersNoLongerBelowFloor,
                             int tiersNewlyBelowSuggested, List<ImpactQuote> quotes) {
    }

    private final PricingPolicyJpaRepository policies;
    private final MarginPolicyProductTypeJpaRepository typePairs;
    private final MarginPolicyChangeJpaRepository changes;
    private final SkuCostSheetJpaRepository sheets;
    private final SkuMarginOverrideJpaRepository bands;
    private final DraftQuoteTiers draftTiers;
    private final MarginPolicyReader reader;
    private final CostSheetService costSheets;
    private final PrintProductTypes printProductTypes;
    private final CustomerService customers;
    private final IdentityService identity;
    private final Clock clock;

    MarginPolicyService(PricingPolicyJpaRepository policies, MarginPolicyProductTypeJpaRepository typePairs,
                        MarginPolicyChangeJpaRepository changes, SkuCostSheetJpaRepository sheets,
                        SkuMarginOverrideJpaRepository bands, DraftQuoteTiers draftTiers, MarginPolicyReader reader,
                        CostSheetService costSheets, PrintProductTypes printProductTypes, CustomerService customers,
                        IdentityService identity, Clock clock) {
        this.policies = policies;
        this.typePairs = typePairs;
        this.changes = changes;
        this.sheets = sheets;
        this.bands = bands;
        this.draftTiers = draftTiers;
        this.reader = reader;
        this.costSheets = costSheets;
        this.printProductTypes = printProductTypes;
        this.customers = customers;
        this.identity = identity;
        this.clock = clock;
    }

    /** Layer (a) and every print product type with its pair, or none. */
    @Transactional(readOnly = true)
    public PolicyView view() {
        PricingPolicyJpaEntity row = policyRow();
        Map<UUID, MarginPolicyProductTypeJpaEntity> pairs = typePairs.findAll().stream().collect(Collectors.toMap(
                MarginPolicyProductTypeJpaEntity::getPrintProductTypeId, Function.identity()));
        List<ProductTypeView> types = printProductTypes.all().stream().map(type -> {
            MarginPolicyProductTypeJpaEntity pair = pairs.get(type.id());
            return new ProductTypeView(type.id(), type.code(), type.name(), type.shape(), type.status(),
                    pair == null ? null : typePair(pair));
        }).toList();
        return new PolicyView(defaults(row), types);
    }

    /**
     * Layer (a) and the settings saved; one log row per field moved, none when nothing moved.
     *
     * @throws BusinessException {@code OPTIMISTIC_LOCK} when someone saved since {@code version};
     *         {@code MARGIN_POLICY_INVALID}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "margin-policy", resourceId = "'DEFAULT'")
    public PolicyView updateDefault(UpdateDefaultCommand command, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        PricingPolicy after = new PricingPolicy(new MarginPair(command.minMarkupPercent(),
                command.targetMarkupPercent()), command.suggestedPriceStep(), command.costValidityDays(),
                command.costExpiryNoticeDays(), command.costDigestTime(), command.costRequestDueHours(),
                command.priceReviewDueHours());
        String note = note(command.note(), false);
        PricingPolicyJpaEntity row = policies.lockSingle()
                .orElseThrow(() -> new IllegalStateException("ordering.pricing_policy has no row"));
        requireVersion(row.getVersion(), command.version());
        List<PricingPolicy.Change> moved = CostSheetPersistenceMapper.toDomain(row).changesTo(after);
        if (moved.isEmpty()) {
            return view();
        }
        row.apply(after.pair().minPercent(), after.pair().targetPercent(), after.priceStep(),
                after.costValidityDays(), after.costExpiryNoticeDays(), after.costDigestTime(),
                after.costRequestDueHours(), after.priceReviewDueHours(), actor);
        policies.saveAndFlush(row);
        Instant now = clock.instant();
        for (PricingPolicy.Change change : moved) {
            MarginPair before = change.pairBefore();
            MarginPair afterPair = change.pairAfter();
            log(new MarginPolicyChangeJpaEntity.Values(MarginLayer.DEFAULT.name(), null, null, null,
                    change.field().name(), before == null ? null : before.minPercent(),
                    before == null ? null : before.targetPercent(), afterPair == null ? null : afterPair.minPercent(),
                    afterPair == null ? null : afterPair.targetPercent(), change.valueBefore(), change.valueAfter(),
                    note, null), actor, now);
        }
        return view();
    }

    /**
     * The pair of a print product type, new ({@code version} null) or changed.
     *
     * @throws BusinessException {@code PRINT_PRODUCT_TYPE_NOT_FOUND}; {@code OPTIMISTIC_LOCK} when the type got a pair
     *         or a change since it was read; {@code MARGIN_POLICY_INVALID}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "margin-policy-product-type", resourceId = "#typeId")
    public ProductTypeView putProductType(UUID typeId, Long version, BigDecimal minMarkupPercent,
                                          BigDecimal targetMarkupPercent, String note, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        MarginPair pair = new MarginPair(minMarkupPercent, targetMarkupPercent);
        String why = note(note, false);
        PrintProductTypeSummary type = type(typeId);
        MarginPolicyProductTypeJpaEntity row = typePairs.findByTypeForUpdate(typeId).orElse(null);
        MarginPair before = null;
        if (row == null) {
            if (version != null) {
                throw stale();
            }
            row = new MarginPolicyProductTypeJpaEntity(Identifiers.newId(), typeId, pair.minPercent(),
                    pair.targetPercent());
        } else {
            if (version == null) {
                throw stale();
            }
            requireVersion(row.getVersion(), version);
            before = new MarginPair(row.getMinMarkupPercent(), row.getTargetMarkupPercent());
            if (before.sameAs(pair)) {
                return productType(type, row);
            }
            row.apply(pair.minPercent(), pair.targetPercent());
        }
        try {
            row = typePairs.saveAndFlush(row);
        } catch (DataIntegrityViolationException firstPairAtOnce) {
            // Two managers giving the type its first pair at once: uk_margin_policy_product_type lets one through.
            throw stale();
        }
        log(new MarginPolicyChangeJpaEntity.Values(MarginLayer.PRODUCT_TYPE.name(), typeId, null, null, "MARKUP",
                before == null ? null : before.minPercent(), before == null ? null : before.targetPercent(),
                pair.minPercent(), pair.targetPercent(), null, null, why, null), actor, clock.instant());
        return productType(type, row);
    }

    /**
     * The type's pair removed: the type follows the company's again.
     *
     * @throws BusinessException {@code PRINT_PRODUCT_TYPE_NOT_FOUND} for a type without a pair;
     *         {@code OPTIMISTIC_LOCK}
     */
    @Transactional
    @Auditable(action = AuditAction.DELETE, resourceType = "margin-policy-product-type", resourceId = "#typeId")
    public void deleteProductType(UUID typeId, long version, String note, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        String why = note(note, false);
        MarginPolicyProductTypeJpaEntity row = typePairs.findByTypeForUpdate(typeId).orElseThrow(() ->
                new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_NOT_FOUND, "Print product type " + typeId
                        + " has no pair of its own"));
        requireVersion(row.getVersion(), version);
        typePairs.delete(row);
        typePairs.flush();
        log(new MarginPolicyChangeJpaEntity.Values(MarginLayer.PRODUCT_TYPE.name(), typeId, null, null, "MARKUP",
                row.getMinMarkupPercent(), row.getTargetMarkupPercent(), null, null, null, null, why, null),
                actor, clock.instant());
    }

    /**
     * The band of a cost sheet in force, new ({@code version} null) or changed; logged per pair moved.
     *
     * @throws BusinessException {@code COST_SHEET_NOT_FOUND}; {@code COST_SHEET_SUPERSEDED} for a sheet replaced;
     *         {@code OPTIMISTIC_LOCK}; {@code MARGIN_OVERRIDE_REASON_REQUIRED}; {@code MARGIN_POLICY_INVALID} (a pair,
     *         a break the sheet does not have, a band to keep that is not the replaced sheet's)
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "cost-sheet-margin-override", resourceId = "#costSheetId")
    public CostSheetService.SheetView putOverride(UUID costSheetId, PutOverrideCommand command, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        CostSheet sheet = lockSheet(costSheetId);
        SkuMarginOverrideJpaEntity row = bands.findBySheetForUpdate(costSheetId).orElse(null);
        SkuMarginBand before = null;
        if (row == null) {
            if (command.version() != null) {
                throw stale();
            }
        } else {
            if (command.version() == null) {
                throw stale();
            }
            requireVersion(row.getVersion(), command.version());
            before = CostSheetPersistenceMapper.toDomain(bands.findWithBreaks(row.getId()).orElseThrow());
        }
        UUID id = row == null ? Identifiers.newId() : row.getId();
        Instant now = clock.instant();
        SkuMarginBand after;
        if (command.keptFromOverrideId() != null) {
            SkuMarginBand kept = bands.findWithBreaks(command.keptFromOverrideId())
                    .map(CostSheetPersistenceMapper::toDomain)
                    .orElseThrow(() -> new BusinessException(ErrorCode.MARGIN_POLICY_INVALID,
                            "Band " + command.keptFromOverrideId() + " not found"));
            CostSheet keptSheet = sheets.findWithBreaks(List.of(kept.costSheetId())).stream().findFirst()
                    .map(CostSheetPersistenceMapper::toDomain).orElseThrow();
            after = kept.keptOn(id, sheet, keptSheet, command.reason(), actor, now);
        } else {
            after = SkuMarginBand.set(id, sheet, new MarginPair(command.minMarkupPercent(),
                    command.targetMarkupPercent()), command.breaks(), command.reason(), actor, now, null, 0);
        }
        List<MarginPolicyChangeJpaEntity.Values> moved = new ArrayList<>(bandChanges(costSheetId, before, after,
                after.reason()));
        if (moved.isEmpty()) {
            if (Objects.equals(before.reason(), after.reason())
                    && Objects.equals(before.keptFromBandId(), after.keptFromBandId())) {
                return costSheets.get(costSheetId);
            }
            // Only the reason moved: the history still says why the band stands, with the pair as it is.
            moved.add(bandRow(costSheetId, null, before.pair(), after.pair(), after.reason()));
        }
        if (row == null) {
            row = new SkuMarginOverrideJpaEntity(id, costSheetId);
        }
        CostSheetPersistenceMapper.apply(after, row);
        try {
            bands.saveAndFlush(row);
        } catch (DataIntegrityViolationException firstBandAtOnce) {
            // Two managers giving the sheet its first band at once: uk_sku_margin_override_sheet lets one through.
            throw stale();
        }
        moved.forEach(values -> log(values, actor, now));
        return costSheets.get(costSheetId);
    }

    /**
     * The band of a cost sheet in force removed: its breaks follow the type's pair or the company's again.
     *
     * @throws BusinessException {@code COST_SHEET_NOT_FOUND}, also for a sheet without a band;
     *         {@code COST_SHEET_SUPERSEDED}; {@code OPTIMISTIC_LOCK}; {@code MARGIN_OVERRIDE_REASON_REQUIRED} without
     *         a note (a SKU band's history always says why)
     */
    @Transactional
    @Auditable(action = AuditAction.DELETE, resourceType = "cost-sheet-margin-override", resourceId = "#costSheetId")
    public CostSheetService.SheetView deleteOverride(UUID costSheetId, long version, String note, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        String why = note(note, true);
        lockSheet(costSheetId);
        SkuMarginOverrideJpaEntity row = bands.findBySheetForUpdate(costSheetId).orElseThrow(() ->
                new BusinessException(ErrorCode.COST_SHEET_NOT_FOUND, "Cost sheet " + costSheetId
                        + " has no band of its own"));
        requireVersion(row.getVersion(), version);
        SkuMarginBand before = CostSheetPersistenceMapper.toDomain(bands.findWithBreaks(row.getId()).orElseThrow());
        List<MarginPolicyChangeJpaEntity.Values> moved = bandChanges(costSheetId, before, null, why);
        bands.delete(row);
        bands.flush();
        Instant now = clock.instant();
        moved.forEach(values -> log(values, actor, now));
        return costSheets.get(costSheetId);
    }

    /**
     * One SKU's part of "approve and keep as the SKU's band" (B2.3; KE-HOACH 3.10 c): the cost sheet the review's
     * breaks read, those breaks, and the target the Manager typed (null keeps each break's).
     */
    public record ReviewBand(String sku, UUID costSheetId, List<QuotePriceApprovalBand.ApprovedBreak> breaks,
                             BigDecimal typedTarget) {
    }

    /**
     * The approved prices of a price review made the SKUs' bands (B2.3; KE-HOACH 3.10 c; BR-Q16), in the approval's
     * transaction - which holds the quote's lock - so the review, the quote and the bands commit together or not at all.
     * Lock order after the quote: {@code cost-sheet:<sku>} advisory locks in SKU order, then each sheet {@code FOR
     * UPDATE}, then its band - the order every writer of a sheet and its band takes. Logged per pair moved, naming the
     * review.
     *
     * @throws BusinessException {@code PRICE_APPROVAL_BAND_NOT_ALLOWED} when the review is below cost;
     *         {@code COST_SHEET_SUPERSEDED} when a sheet the review read is no longer in force;
     *         {@code MARGIN_POLICY_INVALID} for a typed target out of bounds
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void bandsFromPriceReview(List<ReviewBand> reviewBands, boolean belowCost, String reason, UUID reviewId,
                                     UUID actor) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(reviewId, "reviewId");
        if (belowCost) {
            throw new BusinessException(ErrorCode.PRICE_APPROVAL_BAND_NOT_ALLOWED,
                    "A price below cost is approved for this quote alone, never as the SKU's band")
                    .localized("refusal.quote.priceApprovalBandBelowCost");
        }
        List<ReviewBand> ordered = reviewBands.stream()
                .sorted(java.util.Comparator.comparing(ReviewBand::sku)).toList();
        ordered.stream().map(ReviewBand::sku).distinct().forEach(sku -> sheets.lockKey("cost-sheet:" + sku));
        Instant now = clock.instant();
        MarginPolicyReader.SkuTypes types = reader.types(ordered.stream().map(ReviewBand::sku).toList());
        for (ReviewBand reviewBand : ordered) {
            CostSheet sheet = lockSheet(reviewBand.costSheetId());
            SkuMarginOverrideJpaEntity row = bands.findBySheetForUpdate(sheet.id()).orElse(null);
            SkuMarginBand before = row == null ? null
                    : CostSheetPersistenceMapper.toDomain(bands.findWithBreaks(row.getId()).orElseThrow());
            MarginPolicy policy = reader.policy(List.of(sheet.id()));
            MarginPolicy.PrintProductTypeRef type = types.refs().get(sheet.sku());
            Map<Integer, MarginPair> pairsNow = new java.util.HashMap<>();
            reviewBand.breaks().forEach(b -> pairsNow.put(b.costBreakCartons(),
                    policy.resolve(sheet.id(), b.costBreakCartons(), type).pair()));
            MarginPair otherPair = policy.withBand(sheet.id(), null).resolve(sheet.id(), 1, type).pair();
            UUID id = row == null ? Identifiers.newId() : row.getId();
            SkuMarginBand after = QuotePriceApprovalBand.of(id, sheet, before, pairsNow, otherPair,
                    reviewBand.breaks(), reviewBand.typedTarget(), false, reason, reviewId, actor, now);
            List<MarginPolicyChangeJpaEntity.Values> moved = new ArrayList<>(bandChanges(sheet.id(), before, after,
                    after.reason(), reviewId));
            if (moved.isEmpty()) {
                moved.add(bandRow(sheet.id(), null, before.pair(), after.pair(), after.reason(), reviewId));
            }
            if (row == null) {
                row = new SkuMarginOverrideJpaEntity(id, sheet.id());
            }
            CostSheetPersistenceMapper.apply(after, row);
            bands.saveAndFlush(row);
            moved.forEach(values -> log(values, actor, now));
        }
    }

    /** The history of {@code layer} (null: every layer), newest first. */
    @Transactional(readOnly = true)
    public Page<ChangeView> changes(MarginLayer layer, Instant from, Instant to, Pageable pageable) {
        Page<MarginPolicyChangeJpaEntity> page = changes.search(layer == null ? null : layer.name(), from, to,
                pageable);
        Set<UUID> people = page.getContent().stream().map(MarginPolicyChangeJpaEntity::getChangedBy)
                .collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        Map<UUID, String> typeNames = page.getContent().stream().anyMatch(c -> c.getPrintProductTypeId() != null)
                ? printProductTypes.all().stream().collect(Collectors.toMap(PrintProductTypeSummary::id,
                        PrintProductTypeSummary::name))
                : Map.of();
        Set<UUID> sheetIds = page.getContent().stream().map(MarginPolicyChangeJpaEntity::getCostSheetId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, String> skus = sheetIds.isEmpty() ? Map.of() : sheets.findAllById(sheetIds).stream()
                .collect(Collectors.toMap(SkuCostSheetJpaEntity::getId, SkuCostSheetJpaEntity::getSku));
        return page.map(c -> new ChangeView(c.getId(), MarginLayer.valueOf(c.getLayer()), c.getPrintProductTypeId(),
                of(typeNames, c.getPrintProductTypeId()), c.getCostSheetId(), of(skus, c.getCostSheetId()),
                c.getMinCartons(), c.getField(), c.getMinBefore(), c.getTargetBefore(), c.getMinAfter(),
                c.getTargetAfter(), c.getValueBefore(), c.getValueAfter(), c.getNote(), c.getQuotePriceReviewId(),
                c.getChangedBy(), names.get(c.getChangedBy()), c.getChangedAt()));
    }

    /**
     * What an unsaved change would do to the DRAFT quotes not sent for review (THIET-KE k.1b): every priced tier
     * measured against the policy in force and against the same policy with the change, by the same
     * {@link MarginPolicy} and {@link com.stockflow.order.internal.domain.PriceBand} a send uses. Writes nothing,
     * locks nothing.
     *
     * @throws BusinessException {@code MARGIN_POLICY_INVALID}; {@code PRINT_PRODUCT_TYPE_NOT_FOUND};
     *         {@code COST_SHEET_NOT_FOUND}; {@code COST_SHEET_SUPERSEDED}
     */
    @Transactional(readOnly = true)
    public ImpactView impact(ImpactCommand command, UUID actor) {
        if (command.layer() == null) {
            throw new BusinessException(ErrorCode.MARGIN_POLICY_INVALID, "The layer is required",
                    List.of(com.stockflow.common.api.FieldError.of("layer", "The layer is required")));
        }
        MarginPair pair = new MarginPair(command.minMarkupPercent(), command.targetMarkupPercent());
        List<DraftQuoteTiers.DraftTier> tiers = draftTiers.all();
        Set<String> skus = tiers.stream().map(DraftQuoteTiers.DraftTier::sku).collect(Collectors.toSet());
        LocalDate today = BusinessCalendar.date(clock.instant());
        CostBands bandsRead = reader.bandsOf(skus, today);
        MarginPolicy now = bandsRead.policy();
        MarginPolicy draft = switch (command.layer()) {
            case DEFAULT -> {
                PricingPolicy company = now.company();
                yield now.withCompany(new PricingPolicy(pair, command.suggestedPriceStep() == null
                        ? company.priceStep() : command.suggestedPriceStep(), company.costValidityDays(),
                        company.costExpiryNoticeDays(), company.costDigestTime(), company.costRequestDueHours(),
                        company.priceReviewDueHours()));
            }
            case PRODUCT_TYPE -> now.withProductType(type(command.key()).id(), pair);
            case SKU -> {
                CostSheet sheet = sheetInForce(command.key());
                yield now.withBand(sheet.id(), SkuMarginBand.set(null, sheet, pair, command.breaks(),
                        "impact preview", actor, clock.instant(), null, 0));
            }
        };

        int newlyBelowFloor = 0;
        int noLongerBelowFloor = 0;
        int newlyBelowSuggested = 0;
        Map<UUID, List<ImpactTier>> moved = new LinkedHashMap<>();
        Map<UUID, DraftQuoteTiers.DraftTier> quotes = new LinkedHashMap<>();
        for (DraftQuoteTiers.DraftTier tier : tiers) {
            quotes.putIfAbsent(tier.quoteId(), tier);
            CostBands.Reading before = bandsRead.read(tier.sku(), tier.cartons());
            CostBands.Reading after = bandsRead.read(tier.sku(), tier.cartons(), draft);
            if (!before.priced() || !after.priced()) {
                continue;
            }
            PriceZone zoneBefore = before.band().zoneOf(tier.unitPrice());
            PriceZone zoneAfter = after.band().zoneOf(tier.unitPrice());
            if (!zoneBefore.needsApproval() && zoneAfter.needsApproval()) {
                newlyBelowFloor++;
            }
            if (zoneBefore.needsApproval() && !zoneAfter.needsApproval()) {
                noLongerBelowFloor++;
            }
            if (zoneBefore == PriceZone.AT_OR_ABOVE_SUGGESTED && zoneAfter != PriceZone.AT_OR_ABOVE_SUGGESTED) {
                newlyBelowSuggested++;
            }
            if (zoneBefore != zoneAfter) {
                moved.computeIfAbsent(tier.quoteId(), q -> new ArrayList<>()).add(new ImpactTier(tier.sku(),
                        tier.cartons(), tier.unitPrice(), zoneBefore, zoneAfter, before.band().floorUnitPrice(),
                        after.band().floorUnitPrice(), before.band().suggestedUnitPrice(),
                        after.band().suggestedUnitPrice()));
            }
        }
        List<UUID> shown = moved.keySet().stream().limit(IMPACT_QUOTES_SHOWN).toList();
        Set<UUID> customerIds = new HashSet<>();
        Set<UUID> salesIds = new HashSet<>();
        shown.forEach(id -> {
            customerIds.add(quotes.get(id).customerId());
            if (quotes.get(id).salesOwnerId() != null) {
                salesIds.add(quotes.get(id).salesOwnerId());
            }
        });
        Map<UUID, String> customerNames = customerIds.isEmpty() ? Map.of() : customers.fullNames(customerIds);
        Map<UUID, String> salesNames = salesIds.isEmpty() ? Map.of() : identity.displayNames(salesIds);
        List<ImpactQuote> listed = shown.stream().map(id -> {
            DraftQuoteTiers.DraftTier first = quotes.get(id);
            return new ImpactQuote(id, first.quoteNumber(), customerNames.get(first.customerId()),
                    of(salesNames, first.salesOwnerId()), moved.get(id));
        }).toList();
        return new ImpactView(quotes.size(), newlyBelowFloor, noLongerBelowFloor, newlyBelowSuggested, listed);
    }

    /** The log rows of a band moving from {@code before} to {@code after} (either null): one per pair moved. */
    private static List<MarginPolicyChangeJpaEntity.Values> bandChanges(UUID sheetId, SkuMarginBand before,
                                                                        SkuMarginBand after, String note) {
        return bandChanges(sheetId, before, after, note, null);
    }

    /** As above, each row naming the price review the band came from (null: none). */
    private static List<MarginPolicyChangeJpaEntity.Values> bandChanges(UUID sheetId, SkuMarginBand before,
                                                                        SkuMarginBand after, String note,
                                                                        UUID reviewId) {
        List<MarginPolicyChangeJpaEntity.Values> rows = new ArrayList<>();
        MarginPair pairBefore = before == null ? null : before.pair();
        MarginPair pairAfter = after == null ? null : after.pair();
        if (!(pairBefore != null && pairBefore.sameAs(pairAfter))) {
            rows.add(bandRow(sheetId, null, pairBefore, pairAfter, note, reviewId));
        }
        Set<Integer> breaks = new TreeSet<>();
        if (before != null) {
            breaks.addAll(before.breakPairs().keySet());
        }
        if (after != null) {
            breaks.addAll(after.breakPairs().keySet());
        }
        for (Integer minCartons : breaks) {
            MarginPair b = before == null ? null : before.breakPairs().get(minCartons);
            MarginPair a = after == null ? null : after.breakPairs().get(minCartons);
            if (!(b != null && b.sameAs(a))) {
                rows.add(bandRow(sheetId, minCartons, b, a, note, reviewId));
            }
        }
        return rows;
    }

    private static MarginPolicyChangeJpaEntity.Values bandRow(UUID sheetId, Integer minCartons, MarginPair before,
                                                              MarginPair after, String note) {
        return bandRow(sheetId, minCartons, before, after, note, null);
    }

    private static MarginPolicyChangeJpaEntity.Values bandRow(UUID sheetId, Integer minCartons, MarginPair before,
                                                              MarginPair after, String note, UUID reviewId) {
        return new MarginPolicyChangeJpaEntity.Values(MarginLayer.SKU.name(), null, sheetId, minCartons, "MARKUP",
                before == null ? null : before.minPercent(), before == null ? null : before.targetPercent(),
                after == null ? null : after.minPercent(), after == null ? null : after.targetPercent(), null, null,
                note, reviewId);
    }

    private CostSheet lockSheet(UUID costSheetId) {
        SkuCostSheetJpaEntity row = sheets.findByIdForUpdate(costSheetId).orElseThrow(() ->
                new BusinessException(ErrorCode.COST_SHEET_NOT_FOUND, "Cost sheet " + costSheetId + " not found"));
        CostSheet sheet = sheets.findWithBreaks(List.of(row.getId())).stream().findFirst()
                .map(CostSheetPersistenceMapper::toDomain).orElseThrow();
        requireActive(sheet);
        return sheet;
    }

    private CostSheet sheetInForce(UUID costSheetId) {
        if (costSheetId == null) {
            throw new BusinessException(ErrorCode.COST_SHEET_NOT_FOUND, "A cost sheet is required");
        }
        CostSheet sheet = sheets.findWithBreaks(List.of(costSheetId)).stream().findFirst()
                .map(CostSheetPersistenceMapper::toDomain)
                .orElseThrow(() -> new BusinessException(ErrorCode.COST_SHEET_NOT_FOUND,
                        "Cost sheet " + costSheetId + " not found"));
        requireActive(sheet);
        return sheet;
    }

    private static void requireActive(CostSheet sheet) {
        if (sheet.status() != CostSheet.Status.ACTIVE) {
            throw new BusinessException(ErrorCode.COST_SHEET_SUPERSEDED, "Cost sheet " + sheet.id()
                    + " has been replaced", List.of(), Map.<String, Object>of("activeSheetId",
                    String.valueOf(sheet.supersededById())));
        }
    }

    private PrintProductTypeSummary type(UUID typeId) {
        return printProductTypes.find(typeId).orElseThrow(() -> new BusinessException(
                ErrorCode.PRINT_PRODUCT_TYPE_NOT_FOUND, "Print product type " + typeId + " not found"));
    }

    private PricingPolicyJpaEntity policyRow() {
        return policies.findSingle().orElseThrow(() -> new IllegalStateException("ordering.pricing_policy has no row"));
    }

    private DefaultView defaults(PricingPolicyJpaEntity row) {
        String name = row.getUpdatedBy() == null ? null
                : identity.displayNames(Set.of(row.getUpdatedBy())).get(row.getUpdatedBy());
        return new DefaultView(row.getMinMarkupPercent(), row.getTargetMarkupPercent(), row.getSuggestedPriceStep(),
                row.getCostValidityDays(), row.getCostExpiryNoticeDays(), row.getCostDigestTime(),
                row.getCostRequestDueHours(), row.getPriceReviewDueHours(), row.getVersion(), row.getUpdatedBy(),
                name, row.getLastModifiedAt());
    }

    private static TypePairView typePair(MarginPolicyProductTypeJpaEntity row) {
        return new TypePairView(row.getMinMarkupPercent(), row.getTargetMarkupPercent(), row.getVersion());
    }

    private static ProductTypeView productType(PrintProductTypeSummary type, MarginPolicyProductTypeJpaEntity row) {
        return new ProductTypeView(type.id(), type.code(), type.name(), type.shape(), type.status(), typePair(row));
    }

    /** {@code map.get(key)}, null for a null key: the maps other modules answer with refuse a null lookup. */
    static <K, V> V of(Map<K, V> map, K key) {
        return key == null ? null : map.get(key);
    }

    private void log(MarginPolicyChangeJpaEntity.Values values, UUID actor, Instant at) {
        changes.save(new MarginPolicyChangeJpaEntity(Identifiers.newId(), values, actor, at));
    }

    private static void requireVersion(long actual, long expected) {
        if (actual != expected) {
            throw stale();
        }
    }

    private static BusinessException stale() {
        return new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "The margin policy changed since it was read");
    }

    /** A note trimmed, null for none; {@code required}: a SKU band's removal says why. */
    private static String note(String note, boolean required) {
        String trimmed = note == null || note.isBlank() ? null : note.strip();
        if (required && trimmed == null) {
            throw new BusinessException(ErrorCode.MARGIN_OVERRIDE_REASON_REQUIRED, "A reason is required",
                    List.of(com.stockflow.common.api.FieldError.of("note", "A reason is required")));
        }
        if (trimmed != null && trimmed.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The note is at most 500 characters",
                    List.of(com.stockflow.common.api.FieldError.of("note", "The note is at most 500 characters")));
        }
        return trimmed;
    }
}
