package com.stockflow.order.internal.entity;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.quote_line} with its price breaks ({@code ordering.quote_price_tier}). A row is a carton line
 * ({@code sku}, {@code uomConversionId}, {@code cartons}, {@code unitsPerCarton}, 4B-2) or a line drafted before on a
 * blank and a design ({@code blankSku}, {@code designSnapshotId}, {@code quantity}); {@code ck_quote_line_shape} lets it
 * be one or the other. Not a
 * {@code BaseEntity}: a line has no version or audit columns of its own — it changes only with its quote,
 * whose version and audit cover it. Persisted by cascade from the quote, never on its own.
 */
@Entity
@Table(name = "quote_line", schema = "ordering")
public class QuoteLineJpaEntity {

    /**
     * A price break, with the band it was sent with (B2.3, THIET-KE c.9): the band columns are all null on a draft, a
     * KEEP line and a legacy line ({@code ck_quote_price_tier_band_all}), all set from the send on.
     */
    @Embeddable
    public static class Tier {

        @Column(name = "min_quantity", nullable = false)
        private int minQuantity;

        @Column(name = "unit_price", nullable = false, precision = 19, scale = 4)
        private BigDecimal unitPrice;

        @Column(name = "cost_sheet_id") private UUID costSheetId;
        @Column(name = "cost_break_cartons") private Integer costBreakCartons;
        @Column(name = "unit_cost", precision = 19, scale = 0) private BigDecimal unitCost;
        @Column(name = "min_markup_percent", precision = 6, scale = 2) private BigDecimal minMarkupPercent;
        @Column(name = "target_markup_percent", precision = 6, scale = 2) private BigDecimal targetMarkupPercent;
        @Column(name = "floor_unit_price", precision = 19, scale = 0) private BigDecimal floorUnitPrice;
        @Column(name = "suggested_unit_price", precision = 19, scale = 0) private BigDecimal suggestedUnitPrice;
        @Column(name = "suggested_price_step") private Integer suggestedPriceStep;
        @Column(name = "band_layer", length = 16) private String bandLayer;
        @Column(name = "print_product_type_id") private UUID printProductTypeId;
        @Column(name = "price_zone", length = 24) private String priceZone;
        @Column(name = "band_snapshot_at") private Instant bandSnapshotAt;

        protected Tier() {
        }

        public Tier(int minQuantity, BigDecimal unitPrice) {
            this.minQuantity = minQuantity;
            this.unitPrice = unitPrice;
        }

        /** A break with its band; every band argument null for none. */
        public Tier(int minQuantity, BigDecimal unitPrice, UUID costSheetId, Integer costBreakCartons,
                    BigDecimal unitCost, BigDecimal minMarkupPercent, BigDecimal targetMarkupPercent,
                    BigDecimal floorUnitPrice, BigDecimal suggestedUnitPrice, Integer suggestedPriceStep,
                    String bandLayer, UUID printProductTypeId, String priceZone, Instant bandSnapshotAt) {
            this(minQuantity, unitPrice);
            this.costSheetId = costSheetId;
            this.costBreakCartons = costBreakCartons;
            this.unitCost = unitCost;
            this.minMarkupPercent = minMarkupPercent;
            this.targetMarkupPercent = targetMarkupPercent;
            this.floorUnitPrice = floorUnitPrice;
            this.suggestedUnitPrice = suggestedUnitPrice;
            this.suggestedPriceStep = suggestedPriceStep;
            this.bandLayer = bandLayer;
            this.printProductTypeId = printProductTypeId;
            this.priceZone = priceZone;
            this.bandSnapshotAt = bandSnapshotAt;
        }

        /**
         * Whether {@code other} holds the same break and band: a save that changes neither leaves the rows alone, one
         * that takes or clears a band rewrites them (the send stores the band with no other change).
         */
        boolean sameAs(Tier other) {
            return minQuantity == other.minQuantity && unitPrice.compareTo(other.unitPrice) == 0
                    && java.util.Objects.equals(costSheetId, other.costSheetId)
                    && java.util.Objects.equals(costBreakCartons, other.costBreakCartons)
                    && same(unitCost, other.unitCost) && same(minMarkupPercent, other.minMarkupPercent)
                    && same(targetMarkupPercent, other.targetMarkupPercent)
                    && same(floorUnitPrice, other.floorUnitPrice) && same(suggestedUnitPrice, other.suggestedUnitPrice)
                    && java.util.Objects.equals(suggestedPriceStep, other.suggestedPriceStep)
                    && java.util.Objects.equals(bandLayer, other.bandLayer)
                    && java.util.Objects.equals(printProductTypeId, other.printProductTypeId)
                    && java.util.Objects.equals(priceZone, other.priceZone)
                    && (bandSnapshotAt == null ? other.bandSnapshotAt == null
                            : other.bandSnapshotAt != null && micros(bandSnapshotAt) == micros(other.bandSnapshotAt));
        }

        /** To the microsecond, as timestamptz keeps it: a band read back is the band written. */
        private static long micros(Instant at) {
            return at.getEpochSecond() * 1_000_000 + at.getNano() / 1_000;
        }

        private static boolean same(BigDecimal a, BigDecimal b) {
            return a == null ? b == null : b != null && a.compareTo(b) == 0;
        }

        public int getMinQuantity() { return minQuantity; }
        public BigDecimal getUnitPrice() { return unitPrice; }
        public UUID getCostSheetId() { return costSheetId; }
        public Integer getCostBreakCartons() { return costBreakCartons; }
        public BigDecimal getUnitCost() { return unitCost; }
        public BigDecimal getMinMarkupPercent() { return minMarkupPercent; }
        public BigDecimal getTargetMarkupPercent() { return targetMarkupPercent; }
        public BigDecimal getFloorUnitPrice() { return floorUnitPrice; }
        public BigDecimal getSuggestedUnitPrice() { return suggestedUnitPrice; }
        public Integer getSuggestedPriceStep() { return suggestedPriceStep; }
        public String getBandLayer() { return bandLayer; }
        public UUID getPrintProductTypeId() { return printProductTypeId; }
        public String getPriceZone() { return priceZone; }
        public Instant getBandSnapshotAt() { return bandSnapshotAt; }
    }

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "quote_id", nullable = false, updatable = false)
    private QuoteJpaEntity quote;

    @Column(name = "line_no", nullable = false)
    private int lineNo;

    @Column(name = "sku", length = 64)
    private String sku;

    @Column(name = "uom_conversion_id")
    private UUID uomConversionId;

    @Column(name = "cartons")
    private Integer cartons;

    @Column(name = "units_per_carton")
    private Integer unitsPerCarton;

    @Column(name = "accepted_cartons")
    private Integer acceptedCartons;

    @Column(name = "tax_class", length = 16)
    private String taxClass;

    @Column(name = "tax_rate", precision = 5, scale = 2)
    private BigDecimal taxRate;

    @Column(name = "blank_sku", length = 64)
    private String blankSku;

    @Column(name = "design_snapshot_id")
    private UUID designSnapshotId;

    @Column(name = "print_spec", length = 2000)
    private String printSpec;

    @Column(name = "quantity")
    private Integer quantity;

    @Column(name = "accepted_quantity")
    private Integer acceptedQuantity;

    @Column(name = "accepted_unit_price", precision = 19, scale = 4)
    private BigDecimal acceptedUnitPrice;

    /** Migration ordering_quote_line_batches_and_surcharge (VC-10): the line's cartons per planned delivery batch ({@code ck_quote_line_batch_cartons}). */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "batch_cartons", columnDefinition = "integer[]")
    private Integer[] batchCartons;

    /** Migration ordering_quote_line_batches_and_surcharge (VC-2): the shipping surcharge per carton, whole VND. */
    @Column(name = "shipping_surcharge_per_carton", precision = 19, scale = 4)
    private BigDecimal shippingSurchargePerCarton;

    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "quote_price_tier", schema = "ordering",
            joinColumns = @JoinColumn(name = "quote_line_id"))
    @OrderBy("minQuantity")
    private List<Tier> tiers = new ArrayList<>();

    protected QuoteLineJpaEntity() {
    }

    public QuoteLineJpaEntity(UUID id) {
        this.id = id;
    }

    void attachTo(QuoteJpaEntity owner) {
        this.quote = owner;
    }

    /** A carton line: the columns of a line drafted before are cleared. */
    public void applyCartons(int lineNo, String sku, UUID uomConversionId, int unitsPerCarton, int cartons,
                             List<Tier> tiers, Integer acceptedCartons, BigDecimal acceptedUnitPrice, String taxClass,
                             BigDecimal taxRate) {
        this.lineNo = lineNo;
        this.taxClass = taxClass;
        this.taxRate = taxRate;
        this.sku = sku;
        this.uomConversionId = uomConversionId;
        this.unitsPerCarton = unitsPerCarton;
        this.cartons = cartons;
        this.acceptedCartons = acceptedCartons;
        this.blankSku = null;
        this.designSnapshotId = null;
        this.printSpec = null;
        this.quantity = null;
        this.acceptedQuantity = null;
        replaceTiers(tiers);
        this.acceptedUnitPrice = acceptedUnitPrice;
    }

    /**
     * The shipping of a carton line (VC-2, VC-10, VC-11). The array is rewritten only when it changed, so saving the
     * quote for another reason does not touch the column.
     */
    /** Flow audit 2026-12-03 §6: on a supplement, what the line does to the order; all null on a standard quote. */
    @Column(name = "line_role", length = 8)
    private String lineRole;

    @Column(name = "amends_order_line_id")
    private UUID amendsOrderLineId;

    @Column(name = "cartons_before")
    private Integer cartonsBefore;

    @Column(name = "unit_price_before", precision = 19, scale = 4)
    private BigDecimal unitPriceBefore;

    public void applyAmendment(String role, UUID orderLineId, Integer cartonsBefore, BigDecimal unitPriceBefore) {
        this.lineRole = role;
        this.amendsOrderLineId = orderLineId;
        this.cartonsBefore = cartonsBefore;
        this.unitPriceBefore = unitPriceBefore;
    }

    public String getLineRole() { return lineRole; }
    public UUID getAmendsOrderLineId() { return amendsOrderLineId; }
    public Integer getCartonsBefore() { return cartonsBefore; }
    public BigDecimal getUnitPriceBefore() { return unitPriceBefore; }

    /** Pricing plan 2026-12-03 section 4: a surcharge per carton and the reason the customer reads; both null for none. */
    @Column(name = "carton_surcharge_per_carton", precision = 19, scale = 4)
    private BigDecimal cartonSurchargePerCarton;
    @Column(name = "carton_surcharge_reason", length = 200)
    private String cartonSurchargeReason;

    public BigDecimal getCartonSurchargePerCarton() { return cartonSurchargePerCarton; }
    public String getCartonSurchargeReason() { return cartonSurchargeReason; }

    /** Quote rework 18/12: the pricing request line this line prices; NULL on a quote of before. */
    @Column(name = "pricing_request_line_id")
    private java.util.UUID pricingRequestLineId;

    public java.util.UUID getPricingRequestLineId() { return pricingRequestLineId; }
    public void pricingRequestLine(java.util.UUID id) { this.pricingRequestLineId = id; }

    public void applyCartonSurcharge(BigDecimal perCarton, String reason) {
        this.cartonSurchargePerCarton = perCarton;
        this.cartonSurchargeReason = reason;
    }

    public void applyShipping(List<Integer> batchCartons, BigDecimal shippingSurchargePerCarton) {
        Integer[] next = batchCartons == null ? null : batchCartons.toArray(Integer[]::new);
        if (!java.util.Arrays.equals(next, this.batchCartons)) {
            this.batchCartons = next;
        }
        this.shippingSurchargePerCarton = shippingSurchargePerCarton;
    }

    /** A line drafted before 4B-2, written back as it was: a blank, a design, units. */
    public void applyLegacy(int lineNo, String blankSku, UUID designSnapshotId, String printSpec, int quantity,
                            List<Tier> tiers, Integer acceptedQuantity, BigDecimal acceptedUnitPrice) {
        this.lineNo = lineNo;
        this.blankSku = blankSku;
        this.designSnapshotId = designSnapshotId;
        this.printSpec = printSpec;
        this.quantity = quantity;
        this.acceptedQuantity = acceptedQuantity;
        this.taxClass = null;
        this.taxRate = null;
        this.batchCartons = null;
        this.shippingSurchargePerCarton = null;
        this.cartonSurchargePerCarton = null;
        this.cartonSurchargeReason = null;
        this.sku = null;
        this.uomConversionId = null;
        this.unitsPerCarton = null;
        this.cartons = null;
        this.acceptedCartons = null;
        replaceTiers(tiers);
        this.acceptedUnitPrice = acceptedUnitPrice;
    }

    /**
     * Rewrites the tiers only when they changed - a price, or a band taken or cleared - so saving the quote for another
     * reason leaves their rows alone (once the quote is not a draft, tg_quote_price_tier_band_frozen refuses any rewrite).
     */
    private void replaceTiers(List<Tier> next) {
        boolean same = next.size() == tiers.size();
        for (int i = 0; same && i < next.size(); i++) {
            same = next.get(i).sameAs(tiers.get(i));
        }
        if (!same) {
            this.tiers.clear();
            this.tiers.addAll(next);
        }
    }

    public UUID getId() { return id; }
    public int getLineNo() { return lineNo; }
    public String getSku() { return sku; }
    public UUID getUomConversionId() { return uomConversionId; }
    public Integer getCartons() { return cartons; }
    public Integer getUnitsPerCarton() { return unitsPerCarton; }
    public Integer getAcceptedCartons() { return acceptedCartons; }
    public String getTaxClass() { return taxClass; }
    public BigDecimal getTaxRate() { return taxRate; }
    public String getBlankSku() { return blankSku; }
    public UUID getDesignSnapshotId() { return designSnapshotId; }
    public String getPrintSpec() { return printSpec; }
    public Integer getQuantity() { return quantity; }
    public Integer getAcceptedQuantity() { return acceptedQuantity; }
    public BigDecimal getAcceptedUnitPrice() { return acceptedUnitPrice; }
    public List<Tier> getTiers() { return tiers; }
    public List<Integer> getBatchCartons() { return batchCartons == null ? null : List.of(batchCartons); }
    public BigDecimal getShippingSurchargePerCarton() { return shippingSurchargePerCarton; }
}
