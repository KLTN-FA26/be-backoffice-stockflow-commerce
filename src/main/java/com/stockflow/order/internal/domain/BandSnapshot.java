package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The price band a price break was sent with (ADR-0021; KE-HOACH 3.5, 3.7; THIET-KE-DU-LIEU c.9; BR-Q12): the cost
 * sheet and break it read, the unit cost, the markup pair and where it came from, the floor and the suggested price,
 * and the zone the break's price fell in. Taken when the quote is sent or sent for review, kept on the break
 * ({@code ordering.quote_price_tier}) and never worked out again: a later cost or policy change moves the drafts, not
 * what the customer was offered.
 *
 * <p>The figures are those of the {@link PriceBand} read at the send - the one place prices are rounded - and the zone
 * is {@link PriceZone#of}; {@code ck_quote_price_tier_floor}, {@code ck_quote_price_tier_suggested} and
 * {@code ck_quote_price_tier_zone} state the same three rules again.</p>
 *
 * @param printProductTypeId the SKU's print product type at the send; null for a SKU with none
 */
public record BandSnapshot(UUID costSheetId, int costBreakCartons, BigDecimal unitCost, MarginPair pair,
                           BigDecimal floorUnitPrice, BigDecimal suggestedUnitPrice, int priceStep, Layer layer,
                           UUID printProductTypeId, PriceZone zone, Instant takenAt) {

    /**
     * Where the pair came from, as {@code quote_price_tier.band_layer} names it: {@link MarginLayer}, with the SKU band
     * told apart by whether the pair was the band's own for that break.
     */
    public enum Layer {
        DEFAULT, PRODUCT_TYPE, SKU, SKU_BREAK;

        /** The layer of {@code band}, SKU_BREAK when the SKU band has a pair of its own for the break read. */
        public static Layer of(MarginLayer layer, boolean ownBreakPair) {
            return switch (layer) {
                case DEFAULT -> DEFAULT;
                case PRODUCT_TYPE -> PRODUCT_TYPE;
                case SKU -> ownBreakPair ? SKU_BREAK : SKU;
            };
        }
    }

    public BandSnapshot {
        Objects.requireNonNull(costSheetId, "costSheetId");
        Objects.requireNonNull(unitCost, "unitCost");
        Objects.requireNonNull(pair, "pair");
        Objects.requireNonNull(floorUnitPrice, "floorUnitPrice");
        Objects.requireNonNull(suggestedUnitPrice, "suggestedUnitPrice");
        Objects.requireNonNull(layer, "layer");
        Objects.requireNonNull(zone, "zone");
        Objects.requireNonNull(takenAt, "takenAt");
        if (layer == Layer.PRODUCT_TYPE && printProductTypeId == null) {
            throw new IllegalArgumentException("A pair of a print product type names the type");
        }
    }

    /** The snapshot of {@code band}, read at break {@code costBreakCartons} of {@code costSheetId}, for {@code price}. */
    public static BandSnapshot of(UUID costSheetId, int costBreakCartons, PriceBand band, boolean ownBreakPair,
                                  UUID printProductTypeId, BigDecimal unitPrice, Instant takenAt) {
        return new BandSnapshot(costSheetId, costBreakCartons, band.unitCost(), band.pair(), band.floorUnitPrice(),
                band.suggestedUnitPrice(), band.priceStep(), Layer.of(band.layer(), ownBreakPair), printProductTypeId,
                band.zoneOf(unitPrice), takenAt);
    }

    /** The band this snapshot keeps, to read a margin from it. */
    public PriceBand band() {
        MarginLayer marginLayer = switch (layer) {
            case DEFAULT -> MarginLayer.DEFAULT;
            case PRODUCT_TYPE -> MarginLayer.PRODUCT_TYPE;
            case SKU, SKU_BREAK -> MarginLayer.SKU;
        };
        return new PriceBand(unitCost, pair, marginLayer, priceStep, floorUnitPrice, suggestedUnitPrice);
    }
}
