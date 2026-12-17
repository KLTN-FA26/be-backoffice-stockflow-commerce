package com.stockflow.order.internal.domain;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * One consistent picture of the three layers of the margin policy (ADR-0021; KE-HOACH 3.3, 5.2; BR-Q05): the company
 * default, the print product types' pairs, and the SKU bands of the cost sheets the caller asked about. Read once and
 * asked for every tier, so two tiers of one quote are never measured against two policies.
 *
 * <p>{@link #resolve}: the most specific layer wins - the band's pair of the break, then the band's pair, then the
 * pair of the SKU's print product type while it is ACTIVE (an INACTIVE type does not apply), then the company's.</p>
 *
 * <p>The {@code with...} methods answer the same picture with one layer replaced, unsaved: the impact preview measures
 * the drafts against it and writes nothing.</p>
 */
public final class MarginPolicy {

    /** The print product type of a SKU, as far as the policy cares: which, and whether its pair applies. */
    public record PrintProductTypeRef(UUID id, boolean active) {

        public PrintProductTypeRef {
            Objects.requireNonNull(id, "id");
        }
    }

    /** The pair a break takes and the layer it came from. */
    public record Resolved(MarginPair pair, MarginLayer layer) {
    }

    private final PricingPolicy company;
    private final Map<UUID, MarginPair> productTypePairs;
    private final Map<UUID, SkuMarginBand> bandsBySheet;

    /**
     * @param productTypePairs layer (b), by print product type id
     * @param bandsBySheet     layer (c), by cost sheet id - those of the sheets the caller reads, not necessarily all
     */
    public MarginPolicy(PricingPolicy company, Map<UUID, MarginPair> productTypePairs,
                        Map<UUID, SkuMarginBand> bandsBySheet) {
        this.company = Objects.requireNonNull(company, "company");
        this.productTypePairs = Map.copyOf(productTypePairs);
        this.bandsBySheet = Map.copyOf(bandsBySheet);
    }

    /**
     * The pair of the break starting at {@code breakMinCartons} cartons of sheet {@code costSheetId}, for a SKU of
     * print product type {@code type} (null: none found).
     */
    public Resolved resolve(UUID costSheetId, int breakMinCartons, PrintProductTypeRef type) {
        SkuMarginBand band = costSheetId == null ? null : bandsBySheet.get(costSheetId);
        if (band != null) {
            return new Resolved(band.pairAt(breakMinCartons), MarginLayer.SKU);
        }
        if (type != null && type.active()) {
            MarginPair typePair = productTypePairs.get(type.id());
            if (typePair != null) {
                return new Resolved(typePair, MarginLayer.PRODUCT_TYPE);
            }
        }
        return new Resolved(company.pair(), MarginLayer.DEFAULT);
    }

    /** The band of {@code costBreak} of sheet {@code costSheetId}, rounded by this policy's step. */
    public PriceBand band(UUID costSheetId, CostBreak costBreak, PrintProductTypeRef type) {
        Resolved resolved = resolve(costSheetId, costBreak.minCartons(), type);
        return PriceBand.of(costBreak.unitCost(), resolved.pair(), resolved.layer(), company.priceStep());
    }

    /** This picture with the company layer replaced. */
    public MarginPolicy withCompany(PricingPolicy replacement) {
        return new MarginPolicy(replacement, productTypePairs, bandsBySheet);
    }

    /** This picture with the pair of {@code typeId} replaced; {@code pair} null removes it (back to the default). */
    public MarginPolicy withProductType(UUID typeId, MarginPair pair) {
        Map<UUID, MarginPair> pairs = new HashMap<>(productTypePairs);
        if (pair == null) {
            pairs.remove(typeId);
        } else {
            pairs.put(typeId, pair);
        }
        return new MarginPolicy(company, pairs, bandsBySheet);
    }

    /** This picture with the band of {@code costSheetId} replaced; {@code band} null removes it. */
    public MarginPolicy withBand(UUID costSheetId, SkuMarginBand band) {
        Map<UUID, SkuMarginBand> bands = new HashMap<>(bandsBySheet);
        if (band == null) {
            bands.remove(costSheetId);
        } else {
            bands.put(costSheetId, band);
        }
        return new MarginPolicy(company, productTypePairs, bands);
    }

    public PricingPolicy company() { return company; }
    public int priceStep() { return company.priceStep(); }
    public Map<UUID, MarginPair> productTypePairs() { return productTypePairs; }
    /** The band of a sheet, if the picture holds one. */
    public SkuMarginBand bandOf(UUID costSheetId) { return bandsBySheet.get(costSheetId); }
}
