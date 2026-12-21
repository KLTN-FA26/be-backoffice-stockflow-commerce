package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.CostBands;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.MarginPair;
import com.stockflow.order.internal.domain.MarginPolicy;
import com.stockflow.order.internal.domain.PricingPolicy;
import com.stockflow.order.internal.domain.SkuMarginBand;
import com.stockflow.order.internal.entity.MarginPolicyProductTypeJpaEntity;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.MarginPolicyProductTypeJpaRepository;
import com.stockflow.order.internal.repository.PricingPolicyJpaRepository;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.order.internal.repository.SkuMarginOverrideJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.PrintProductTypeSummary;
import com.stockflow.product.api.PrintProductTypes;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * One consistent picture of the margin policy and the costs (ADR-0021; KE-HOACH 3.3, 5.2), read in a fixed number of
 * statements whatever the number of SKUs: the policy row, the product types' pairs, the bands of the sheets asked
 * about, and the SKUs' print product types (the SKUs' variants, then the product module's three reads). What every
 * reader of a price band starts from - the cost sheet screen, the impact preview, the quote's price check and send
 * (B2.3) - so they all measure a price the same way.
 *
 * <p>Read inside the caller's transaction: a send that locks the sheets first and reads the picture after sees the
 * policy as it stands under those locks.</p>
 */
@Service
public class MarginPolicyReader {

    /** The print product types of a set of SKUs: the type's summary (for names) and the policy's view of it. */
    public record SkuTypes(Map<String, PrintProductTypeSummary> bySku) {

        public Map<String, MarginPolicy.PrintProductTypeRef> refs() {
            return bySku.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                    e -> new MarginPolicy.PrintProductTypeRef(e.getValue().id(), e.getValue().active())));
        }
    }

    private final PricingPolicyJpaRepository policies;
    private final MarginPolicyProductTypeJpaRepository typePairs;
    private final SkuMarginOverrideJpaRepository bands;
    private final SkuCostSheetJpaRepository sheets;
    private final CustomerSkus customerSkus;
    private final PrintProductTypes printProductTypes;

    private final com.stockflow.order.internal.domain.PricingRequestRepository requests;

    MarginPolicyReader(PricingPolicyJpaRepository policies, MarginPolicyProductTypeJpaRepository typePairs,
                       SkuMarginOverrideJpaRepository bands, SkuCostSheetJpaRepository sheets,
                       CustomerSkus customerSkus, PrintProductTypes printProductTypes,
                       com.stockflow.order.internal.domain.PricingRequestRepository requests) {
        this.requests = requests;
        this.policies = policies;
        this.typePairs = typePairs;
        this.bands = bands;
        this.sheets = sheets;
        this.customerSkus = customerSkus;
        this.printProductTypes = printProductTypes;
    }

    /** Layer (a) and the settings: the one row, always there (the migration seeds it). */
    @Transactional(readOnly = true)
    public PricingPolicy company() {
        return CostSheetPersistenceMapper.toDomain(policies.findSingle()
                .orElseThrow(() -> new IllegalStateException("ordering.pricing_policy has no row")));
    }

    /** The policy with the bands of {@code costSheetIds} (none: the bands are not needed). Three statements. */
    @Transactional(readOnly = true)
    public MarginPolicy policy(Collection<UUID> costSheetIds) {
        Map<UUID, MarginPair> pairs = typePairs.findAll().stream().collect(Collectors.toMap(
                MarginPolicyProductTypeJpaEntity::getPrintProductTypeId,
                row -> new MarginPair(row.getMinMarkupPercent(), row.getTargetMarkupPercent())));
        Map<UUID, SkuMarginBand> bandsBySheet = costSheetIds.isEmpty() ? Map.of()
                : bands.findBySheetsWithBreaks(Set.copyOf(costSheetIds)).stream()
                        .map(CostSheetPersistenceMapper::toDomain)
                        .collect(Collectors.toMap(SkuMarginBand::costSheetId, Function.identity()));
        return new MarginPolicy(company(), pairs, bandsBySheet);
    }

    /** The print product types of {@code skus}: absent for a SKU whose variant has none. */
    @Transactional(readOnly = true)
    public SkuTypes types(Collection<String> skus) {
        if (skus.isEmpty()) {
            return new SkuTypes(Map.of());
        }
        Map<String, CustomerSku> found = customerSkus.findAll(Set.copyOf(skus));
        Set<UUID> variants = found.values().stream().map(CustomerSku::sourceVariantId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toCollection(HashSet::new));
        Map<UUID, PrintProductTypeSummary> byVariant = printProductTypes.ofVariants(variants);
        Map<String, PrintProductTypeSummary> bySku = new HashMap<>();
        found.forEach((sku, customerSku) -> {
            PrintProductTypeSummary type = byVariant.get(customerSku.sourceVariantId());
            if (type != null) {
                bySku.put(sku, type);
            }
        });
        return new SkuTypes(Map.copyOf(bySku));
    }

    /**
     * The bands of {@code skus} on {@code day}: their sheets in force, their types and the policy with their bands.
     */
    @Transactional(readOnly = true)
    public CostBands bandsOf(Collection<String> skus, LocalDate day) {
        List<CostSheet> active = skus.isEmpty() ? List.of()
                : sheets.findActiveWithBreaks(Set.copyOf(skus)).stream().map(CostSheetPersistenceMapper::toDomain)
                        .toList();
        return bandsOfSheets(active, types(skus), day);
    }

    /**
     * Quote rework 18/12 (THIET-KE-BE §4 L2): the bands of a quote drawn from pricing request {@code requestId} - the
     * request's own sheets in force on {@code day}, one per SKU, never another request's nor a SKU-level one (D4). A
     * quote of before has no request and reads none: its bands are the snapshots it was sent with.
     */
    @Transactional(readOnly = true)
    public CostBands bandsOfRequest(UUID requestId, Collection<String> skus, LocalDate day) {
        Set<String> asked = Set.copyOf(skus);
        List<CostSheet> ofRequest = requestId == null || asked.isEmpty() ? List.of()
                : sheets.findActiveOfRequest(requestId).stream().filter(row -> asked.contains(row.getSku()))
                        .map(CostSheetPersistenceMapper::toDomain).toList();
        return bandsOfSheets(ofRequest, types(asked), day);
    }

    /**
     * {@link #bandsOfRequest} under the pricing request's row lock (D1: a price approval decides on the costs of the
     * moment it approves): every write of a request's costs - an entry, an extension, a close - locks that row first
     * ({@link CostSheetService}), so no sheet of the request changes before the caller commits. The caller holds its
     * quote's row lock already: quote, then request, never the reverse.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public CostBands bandsOfRequestUnderLock(UUID requestId, Collection<String> skus, LocalDate day) {
        if (requestId != null) {
            requests.findForUpdate(requestId);
        }
        return bandsOfRequest(requestId, skus, day);
    }

    /** The bands of sheets already read, with their SKUs' types. */
    @Transactional(readOnly = true)
    public CostBands bandsOfSheets(Collection<CostSheet> read, SkuTypes types, LocalDate day) {
        MarginPolicy policy = policy(read.stream().map(CostSheet::id).toList());
        Map<String, CostSheet> bySku = new HashMap<>();
        for (CostSheet sheet : read) {
            if (sheet.status() == CostSheet.Status.ACTIVE) {
                bySku.put(sheet.sku(), sheet);
            }
        }
        return new CostBands(policy, bySku, types.refs(), day);
    }
}
