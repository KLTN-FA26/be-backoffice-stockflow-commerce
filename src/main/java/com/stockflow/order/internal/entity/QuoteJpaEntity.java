package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.order.internal.domain.QuoteStatus;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** {@code ordering.quote} (V20261017000300) with its lines. */
@Entity
@Table(name = "quote", schema = "ordering")
public class QuoteJpaEntity extends BaseEntity {

    @Column(name = "quote_number", nullable = false, length = 30, updatable = false)
    private String quoteNumber;

    @Column(name = "request_id", nullable = false, updatable = false)
    private UUID requestId;

    @Column(name = "customer_id", nullable = false, updatable = false)
    private UUID customerId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private QuoteStatus status;

    @Column(name = "revision", nullable = false)
    private int revision;

    // No payment_term or deposit_percent (4B-10 unmapped them, 4B-11 dropped them): a quote has no payment terms; the
    // contract's plan says how the customer pays.

    @Column(name = "valid_until", nullable = false)
    private Instant validUntil;

    @Column(name = "terms", length = 2000)
    private String terms;

    @Column(name = "sent_at")
    private Instant sentAt;

    @Column(name = "sent_by")
    private UUID sentBy;

    /** V20270128000300 (14 BR-26): the customer's Sales owner when drawn up; written once, with the row. */
    @Column(name = "sales_owner_id", updatable = false)
    private UUID salesOwnerId;

    /** V20270301000100 (flow audit 2026-12-03 §2): the design project; set once, from NULL only on a legacy draft. */
    @Column(name = "project_id")
    private UUID projectId;

    /** V20270301000100: drawn up before quotes had a project; a trace written by the migration and never changed. */
    @Column(name = "legacy_no_project", nullable = false, updatable = false)
    private boolean legacyNoProject;

    /** V20270301000200 (flow audit 2026-12-03 §5): why a quote that was sent is a draft again; null otherwise. */
    @Enumerated(EnumType.STRING)
    @Column(name = "revision_cause", length = 20)
    private com.stockflow.order.internal.domain.Quote.RevisionCause revisionCause;

    /** V20270301000200: the reason Sales gave the customer when they took the quote back. */
    @Column(name = "revision_note", length = 2000)
    private String revisionNote;

    @Column(name = "responded_at")
    private Instant respondedAt;

    @Column(name = "responded_by")
    private UUID respondedBy;

    @Column(name = "customer_feedback", length = 2000)
    private String customerFeedback;

    @Column(name = "cancellation_reason", length = 500)
    private String cancellationReason;

    @Column(name = "converted_order_id")
    private UUID convertedOrderId;

    @Column(name = "converted_at")
    private Instant convertedAt;

    /** V20261102040000 (SCRUM-502): the date the customer asks to receive the goods; null when none was asked. */
    @Column(name = "requested_delivery_date")
    private java.time.LocalDate requestedDeliveryDate;

    /** V20270131000300 (QF): in how many deliveries the goods are expected to go; null when Sales gave none. */
    @Column(name = "planned_delivery_batches")
    private Short plannedDeliveryBatches;

    /** V20270131000300 (QF): the province the goods are expected to go to, code and name both or neither. */
    @Column(name = "delivery_province_code", length = 20)
    private String deliveryProvinceCode;

    @Column(name = "delivery_province_name", length = 120)
    private String deliveryProvinceName;

    /**
     * Migration ordering_quote_delivery_address_and_origin (VC-7, VC-8): the book entry the delivery address was taken from (NULL once deleted), and the
     * snapshot of it - all or nothing ({@code ck_quote_delivery_address}).
     */
    @Column(name = "delivery_address_id")
    private UUID deliveryAddressId;
    @Column(name = "delivery_recipient_name", length = 200) private String deliveryRecipientName;
    @Column(name = "delivery_phone", length = 32) private String deliveryPhone;
    @Column(name = "delivery_line1", length = 255) private String deliveryLine1;
    @Column(name = "delivery_line2", length = 255) private String deliveryLine2;
    @Column(name = "delivery_ward_code", length = 20) private String deliveryWardCode;
    @Column(name = "delivery_ward_name", length = 120) private String deliveryWardName;
    @Column(name = "delivery_country_code", length = 2) private String deliveryCountryCode;
    @Column(name = "delivery_postal_code", length = 20) private String deliveryPostalCode;
    @Column(name = "delivery_latitude", precision = 9, scale = 6) private java.math.BigDecimal deliveryLatitude;
    @Column(name = "delivery_longitude", precision = 9, scale = 6) private java.math.BigDecimal deliveryLongitude;
    @Column(name = "delivery_geo_source", length = 16) private String deliveryGeoSource;

    /** Migration ordering_quote_delivery_address_and_origin (VC-9): the warehouse the goods are expected to leave from, for the route only. */
    @Column(name = "origin_warehouse_id")
    private UUID originWarehouseId;

    /** V20261230000200 (14 BR-10): PENDING while the draft waits for its prices to be approved, else NONE. */
    @Column(name = "price_review", nullable = false, length = 16)
    private String priceReview = "NONE";

    @OneToMany(mappedBy = "quote", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    @OrderBy("lineNo")
    private List<QuoteLineJpaEntity> lines = new ArrayList<>();

    @OneToMany(mappedBy = "quote", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    private List<QuoteFeeLineJpaEntity> fees = new ArrayList<>();

    /** Flow audit 2026-12-03 §6: STANDARD or SUPPLEMENT, and what a supplement amends; fixed when drawn up. */
    @Column(name = "kind", nullable = false, length = 16, updatable = false)
    private String kind = "STANDARD";

    /** B3.1: the quote this one was drawn up again from; fixed at insert (tg_quote_requote_source_fixed). */
    @Column(name = "requoted_from_quote_id", updatable = false)
    private UUID requotedFromQuoteId;

    /** B3.1: the order this one was drawn up again from; fixed at insert. */
    @Column(name = "requoted_from_order_id", updatable = false)
    private UUID requotedFromOrderId;

    @Column(name = "base_quote_id", updatable = false)
    private UUID baseQuoteId;

    /**
     * Quote rework 18/12: the costed pricing request the quote was drawn from; moves only while a DRAFT, to a newer
     * revision of the same root (tg_quote_pricing_request_customer).
     */
    @Column(name = "pricing_request_id")
    private UUID pricingRequestId;

    @Column(name = "amends_order_id", updatable = false)
    private UUID amendsOrderId;

    @Column(name = "supplement_no", updatable = false)
    private Integer supplementNo;

    @OneToMany(mappedBy = "quote", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.LAZY)
    private List<QuoteLineRemovalJpaEntity> removals = new ArrayList<>();

    protected QuoteJpaEntity() {
    }

    public QuoteJpaEntity(UUID id, String quoteNumber, UUID requestId, UUID customerId, UUID salesOwnerId) {
        super(id);
        this.quoteNumber = quoteNumber;
        this.requestId = requestId;
        this.customerId = customerId;
        this.salesOwnerId = salesOwnerId;
    }

    public void apply(QuoteStatus status, int revision, Instant validUntil, String terms, Instant sentAt, UUID sentBy, Instant respondedAt,
                      UUID respondedBy, String customerFeedback, String cancellationReason, UUID convertedOrderId,
                      Instant convertedAt, java.time.LocalDate requestedDeliveryDate) {
        this.requestedDeliveryDate = requestedDeliveryDate;
        this.status = status;
        this.revision = revision;
        this.validUntil = validUntil;
        this.terms = terms;
        this.sentAt = sentAt;
        this.sentBy = sentBy;
        this.respondedAt = respondedAt;
        this.respondedBy = respondedBy;
        this.customerFeedback = customerFeedback;
        this.cancellationReason = cancellationReason;
        this.convertedOrderId = convertedOrderId;
        this.convertedAt = convertedAt;
    }

    /** The project (bound once) and why a sent quote is a draft again (flow audit 2026-12-03 §2, §5). */
    public void projectAndRevision(UUID projectId, com.stockflow.order.internal.domain.Quote.RevisionCause cause,
                                   String note) {
        this.projectId = projectId;
        this.revisionCause = cause;
        this.revisionNote = note;
    }

    /** The delivery plan of the offer (QF), changed with it. */
    public void deliveryPlan(Integer plannedDeliveryBatches, String deliveryProvinceCode, String deliveryProvinceName) {
        this.plannedDeliveryBatches = plannedDeliveryBatches == null ? null : plannedDeliveryBatches.shortValue();
        this.deliveryProvinceCode = deliveryProvinceCode;
        this.deliveryProvinceName = deliveryProvinceName;
    }

    /**
     * The delivery address and the origin warehouse of the offer (VC-7, VC-9), changed with it; a null address clears
     * every column of the snapshot.
     */
    public void deliveryAddress(UUID addressId, String recipientName, String phone, String line1, String line2,
                                String wardCode, String wardName, String countryCode, String postalCode,
                                com.stockflow.common.domain.GeoPoint geo, UUID originWarehouseId) {
        this.deliveryAddressId = addressId;
        this.deliveryRecipientName = recipientName;
        this.deliveryPhone = phone;
        this.deliveryLine1 = line1;
        this.deliveryLine2 = line2;
        this.deliveryWardCode = wardCode;
        this.deliveryWardName = wardName;
        this.deliveryCountryCode = countryCode;
        this.deliveryPostalCode = postalCode;
        this.deliveryLatitude = com.stockflow.common.domain.GeoPoint.latitudeOf(geo);
        this.deliveryLongitude = com.stockflow.common.domain.GeoPoint.longitudeOf(geo);
        this.deliveryGeoSource = com.stockflow.common.domain.GeoPoint.sourceOf(geo);
        this.originWarehouseId = originWarehouseId;
    }

    public UUID getDeliveryAddressId() { return deliveryAddressId; }
    public String getDeliveryRecipientName() { return deliveryRecipientName; }
    public String getDeliveryPhone() { return deliveryPhone; }
    public String getDeliveryLine1() { return deliveryLine1; }
    public String getDeliveryLine2() { return deliveryLine2; }
    public String getDeliveryWardCode() { return deliveryWardCode; }
    public String getDeliveryWardName() { return deliveryWardName; }
    public String getDeliveryCountryCode() { return deliveryCountryCode; }
    public String getDeliveryPostalCode() { return deliveryPostalCode; }
    public com.stockflow.common.domain.GeoPoint getDeliveryGeo() {
        return com.stockflow.common.domain.GeoPoint.ofNullable(deliveryLatitude, deliveryLongitude, deliveryGeoSource);
    }
    public UUID getOriginWarehouseId() { return originWarehouseId; }

    public void priceReview(boolean pending) {
        this.priceReview = pending ? "PENDING" : "NONE";
    }

    public boolean isPriceReviewPending() { return "PENDING".equals(priceReview); }

    public void addLine(QuoteLineJpaEntity line) {
        line.attachTo(this);
        lines.add(line);
    }

    public String getQuoteNumber() { return quoteNumber; }
    public UUID getRequestId() { return requestId; }
    public UUID getCustomerId() { return customerId; }
    public QuoteStatus getStatus() { return status; }
    public int getRevision() { return revision; }
    public Instant getValidUntil() { return validUntil; }
    public java.time.LocalDate getRequestedDeliveryDate() { return requestedDeliveryDate; }
    public Integer getPlannedDeliveryBatches() {
        return plannedDeliveryBatches == null ? null : plannedDeliveryBatches.intValue();
    }
    public String getDeliveryProvinceCode() { return deliveryProvinceCode; }
    public String getDeliveryProvinceName() { return deliveryProvinceName; }
    public String getTerms() { return terms; }
    public Instant getSentAt() { return sentAt; }
    public UUID getSentBy() { return sentBy; }
    public UUID getSalesOwnerId() { return salesOwnerId; }
    public UUID getProjectId() { return projectId; }
    public boolean isLegacyNoProject() { return legacyNoProject; }
    public com.stockflow.order.internal.domain.Quote.RevisionCause getRevisionCause() { return revisionCause; }
    public String getRevisionNote() { return revisionNote; }
    public Instant getRespondedAt() { return respondedAt; }
    public UUID getRespondedBy() { return respondedBy; }
    public String getCustomerFeedback() { return customerFeedback; }
    public String getCancellationReason() { return cancellationReason; }
    public UUID getConvertedOrderId() { return convertedOrderId; }
    public Instant getConvertedAt() { return convertedAt; }
    public List<QuoteLineJpaEntity> getLines() { return lines; }

    public void addFee(QuoteFeeLineJpaEntity fee) {
        fee.attachTo(this);
        fees.add(fee);
    }

    public List<QuoteFeeLineJpaEntity> getFees() { return fees; }

    /** §6: marks a new row as a supplement of {@code baseQuoteId} amending {@code amendsOrderId}. */
    public void supplement(UUID baseQuoteId, UUID amendsOrderId, int number) {
        this.kind = "SUPPLEMENT";
        this.baseQuoteId = baseQuoteId;
        this.amendsOrderId = amendsOrderId;
        this.supplementNo = number;
    }

    /** B3.1 (THIET-KE c.11): the quote or order a new row is drawn up again from; set at insert only. */
    public void requotedFrom(UUID quoteId, UUID orderId) {
        this.requotedFromQuoteId = quoteId;
        this.requotedFromOrderId = orderId;
    }

    public UUID getRequotedFromQuoteId() { return requotedFromQuoteId; }
    public UUID getPricingRequestId() { return pricingRequestId; }
    public void pricingRequest(UUID pricingRequestId) { this.pricingRequestId = pricingRequestId; }
    public UUID getRequotedFromOrderId() { return requotedFromOrderId; }

    public String getKind() { return kind; }
    public UUID getBaseQuoteId() { return baseQuoteId; }
    public UUID getAmendsOrderId() { return amendsOrderId; }
    public Integer getSupplementNo() { return supplementNo; }
    public List<QuoteLineRemovalJpaEntity> getRemovals() { return removals; }

    public void addRemoval(QuoteLineRemovalJpaEntity removal) {
        removal.attachTo(this);
        removals.add(removal);
    }
}
