package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.pricing_request} (V20270421000210; quote rework 18/12): what Sales confirmed a customer asked to be
 * priced. What it asks never changes ({@code tg_pricing_request_frozen}): those columns are not updatable here either.
 * Its status and its moments change through {@link #apply}. Its lines ({@link PricingRequestLineJpaEntity}) are written
 * with it, by cascade, and never again.
 *
 * <p>A new request is inserted in its first state (AWAITING_ROUTE, nothing confirmed) and flushed before anything that
 * happened to it in the same transaction is applied: {@code tg_pricing_request_transition} takes no other insert.</p>
 */
@Entity
@Table(name = "pricing_request", schema = "ordering")
public class PricingRequestJpaEntity extends BaseEntity {

    @Column(name = "request_number", nullable = false, updatable = false, length = 32) private String requestNumber;
    @Column(name = "revision_no", nullable = false, updatable = false) private short revisionNo;
    @Column(name = "root_id", nullable = false, updatable = false) private UUID rootId;
    @Column(name = "revision_of_id", updatable = false) private UUID revisionOfId;
    @Column(name = "customer_id", nullable = false, updatable = false) private UUID customerId;
    @Column(name = "project_id", updatable = false) private UUID projectId;
    @Column(name = "source", nullable = false, updatable = false, length = 16) private String source;
    @Column(name = "source_quote_request_id", updatable = false) private UUID sourceQuoteRequestId;
    @Column(name = "requoted_from_quote_id", updatable = false) private UUID requotedFromQuoteId;
    @Column(name = "requoted_from_order_id", updatable = false) private UUID requotedFromOrderId;
    @Column(name = "amends_order_id", updatable = false) private UUID amendsOrderId;
    @Column(name = "status", nullable = false, length = 16) private String status;
    @Column(name = "batch_count", nullable = false, updatable = false) private short batchCount;
    @Column(name = "requested_delivery_date", updatable = false) private LocalDate requestedDeliveryDate;
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "delivery_dates", nullable = false, updatable = false, columnDefinition = "date[]")
    private LocalDate[] deliveryDates = new LocalDate[0];
    /** The book entry; the database sets it to null when the entry is deleted, so it is never written after insert. */
    @Column(name = "delivery_address_id", updatable = false) private UUID deliveryAddressId;
    @Column(name = "delivery_recipient_name", nullable = false, updatable = false, length = 200) private String recipientName;
    @Column(name = "delivery_phone", nullable = false, updatable = false, length = 32) private String phone;
    @Column(name = "delivery_line1", nullable = false, updatable = false, length = 255) private String line1;
    @Column(name = "delivery_line2", updatable = false, length = 255) private String line2;
    @Column(name = "delivery_ward_code", nullable = false, updatable = false, length = 20) private String wardCode;
    @Column(name = "delivery_ward_name", nullable = false, updatable = false, length = 120) private String wardName;
    @Column(name = "delivery_province_code", nullable = false, updatable = false, length = 20) private String provinceCode;
    @Column(name = "delivery_province_name", nullable = false, updatable = false, length = 120) private String provinceName;
    @Column(name = "delivery_country_code", nullable = false, updatable = false, length = 2) private String countryCode;
    @Column(name = "delivery_postal_code", updatable = false, length = 20) private String postalCode;
    @Column(name = "delivery_latitude", updatable = false, precision = 9, scale = 6) private BigDecimal latitude;
    @Column(name = "delivery_longitude", updatable = false, precision = 9, scale = 6) private BigDecimal longitude;
    @Column(name = "delivery_geo_source", updatable = false, length = 16) private String geoSource;
    @Column(name = "sales_note", updatable = false, length = 1000) private String salesNote;
    @Column(name = "revision_reason", updatable = false, length = 500) private String revisionReason;
    @Column(name = "below_moq_note", updatable = false, length = 500) private String belowMoqNote;
    @Column(name = "confirmed_by", nullable = false, updatable = false) private UUID confirmedBy;
    @Column(name = "confirmed_at", nullable = false, updatable = false) private Instant confirmedAt;
    @Column(name = "route_due_at", nullable = false, updatable = false) private Instant routeDueAt;

    @Column(name = "feasibility_confirmed_at") private Instant feasibilityConfirmedAt;
    @Column(name = "feasibility_confirmed_by") private UUID feasibilityConfirmedBy;
    @Column(name = "feasibility_note", length = 1000) private String feasibilityNote;
    @Column(name = "fingerprint", length = 64, columnDefinition = "bpchar(64)") private String fingerprint;
    @Column(name = "route_reminded_at") private Instant routeRemindedAt;
    @Column(name = "route_overdue_notified_at") private Instant routeOverdueNotifiedAt;
    @Column(name = "cost_due_at") private Instant costDueAt;
    @Column(name = "cost_reminded_at") private Instant costRemindedAt;
    @Column(name = "cost_overdue_notified_at") private Instant costOverdueNotifiedAt;
    @Column(name = "costed_at") private Instant costedAt;
    @Column(name = "costed_by") private UUID costedBy;
    @Column(name = "costs_reused_from_id") private UUID costsReusedFromId;
    @Column(name = "quoted_at") private Instant quotedAt;
    @Column(name = "returned_at") private Instant returnedAt;
    @Column(name = "returned_by") private UUID returnedBy;
    @Column(name = "returned_from", length = 16) private String returnedFrom;
    @Column(name = "return_reason", length = 500) private String returnReason;
    @Column(name = "cancelled_at") private Instant cancelledAt;
    @Column(name = "cancelled_by") private UUID cancelledBy;
    @Column(name = "cancel_reason", length = 500) private String cancelReason;
    @Column(name = "superseded_at") private Instant supersededAt;
    @Column(name = "superseded_by_id") private UUID supersededById;

    @OneToMany(mappedBy = "request", cascade = CascadeType.PERSIST, fetch = FetchType.LAZY)
    @OrderBy("lineNo")
    private List<PricingRequestLineJpaEntity> lines = new ArrayList<>();

    protected PricingRequestJpaEntity() {
    }

    /** What a request is born with; {@link #addLine} its lines before it is persisted. */
    public PricingRequestJpaEntity(UUID id, String requestNumber, int revisionNo, UUID rootId, UUID revisionOfId,
                                   UUID customerId, UUID projectId, String source, UUID sourceQuoteRequestId,
                                   UUID requotedFromQuoteId, UUID requotedFromOrderId, UUID amendsOrderId,
                                   String status, int batchCount, LocalDate requestedDeliveryDate,
                                   List<LocalDate> deliveryDates, UUID confirmedBy, Instant confirmedAt,
                                   Instant routeDueAt, String salesNote, String revisionReason) {
        super(id);
        this.revisionReason = revisionReason;
        this.requestNumber = requestNumber;
        this.revisionNo = (short) revisionNo;
        this.rootId = rootId;
        this.revisionOfId = revisionOfId;
        this.customerId = customerId;
        this.projectId = projectId;
        this.source = source;
        this.sourceQuoteRequestId = sourceQuoteRequestId;
        this.requotedFromQuoteId = requotedFromQuoteId;
        this.requotedFromOrderId = requotedFromOrderId;
        this.amendsOrderId = amendsOrderId;
        this.status = status;
        this.batchCount = (short) batchCount;
        this.requestedDeliveryDate = requestedDeliveryDate;
        this.deliveryDates = deliveryDates.toArray(LocalDate[]::new);
        this.confirmedBy = confirmedBy;
        this.confirmedAt = confirmedAt;
        this.routeDueAt = routeDueAt;
        this.salesNote = salesNote;
    }

    /** Why a line is below its SKU's MOQ, set before the first insert; never changed. */
    public void noteBelowMoq(String note) {
        this.belowMoqNote = note;
    }

    /** The delivery address snapshot, set before the first insert. */
    public void deliverTo(UUID addressId, String recipientName, String phone, String line1, String line2,
                          String wardCode, String wardName, String provinceCode, String provinceName,
                          String countryCode, String postalCode, BigDecimal latitude, BigDecimal longitude,
                          String geoSource) {
        this.deliveryAddressId = addressId;
        this.recipientName = recipientName;
        this.phone = phone;
        this.line1 = line1;
        this.line2 = line2;
        this.wardCode = wardCode;
        this.wardName = wardName;
        this.provinceCode = provinceCode;
        this.provinceName = provinceName;
        this.countryCode = countryCode;
        this.postalCode = postalCode;
        this.latitude = latitude;
        this.longitude = longitude;
        this.geoSource = geoSource;
    }

    /** A line, written with the request (cascade). */
    public void addLine(PricingRequestLineJpaEntity line) {
        line.belongTo(this);
        lines.add(line);
    }

    /** The coordinator's confirmation, written once ({@code tg_pricing_request_frozen}). */
    public void confirmFeasibility(Instant at, UUID by, String note) {
        this.feasibilityConfirmedAt = at;
        this.feasibilityConfirmedBy = by;
        this.feasibilityNote = note;
    }

    /** What may change after the request is born: its status, its steps' moments, how it ended. */
    public void apply(String status, String fingerprint, Instant routeRemindedAt,
                      Instant routeOverdueNotifiedAt, Instant costDueAt, Instant costRemindedAt,
                      Instant costOverdueNotifiedAt, Instant costedAt, UUID costedBy, UUID costsReusedFromId,
                      Instant quotedAt, Instant returnedAt, UUID returnedBy, String returnedFrom, String returnReason,
                      Instant cancelledAt, UUID cancelledBy, String cancelReason, Instant supersededAt,
                      UUID supersededById) {
        this.status = status;
        this.fingerprint = fingerprint;
        this.routeRemindedAt = routeRemindedAt;
        this.routeOverdueNotifiedAt = routeOverdueNotifiedAt;
        this.costDueAt = costDueAt;
        this.costRemindedAt = costRemindedAt;
        this.costOverdueNotifiedAt = costOverdueNotifiedAt;
        this.costedAt = costedAt;
        this.costedBy = costedBy;
        this.costsReusedFromId = costsReusedFromId;
        this.quotedAt = quotedAt;
        this.returnedAt = returnedAt;
        this.returnedBy = returnedBy;
        this.returnedFrom = returnedFrom;
        this.returnReason = returnReason;
        this.cancelledAt = cancelledAt;
        this.cancelledBy = cancelledBy;
        this.cancelReason = cancelReason;
        this.supersededAt = supersededAt;
        this.supersededById = supersededById;
    }

    public String getRequestNumber() { return requestNumber; }
    public int getRevisionNo() { return revisionNo; }
    public UUID getRootId() { return rootId; }
    public UUID getRevisionOfId() { return revisionOfId; }
    public UUID getCustomerId() { return customerId; }
    public UUID getProjectId() { return projectId; }
    public String getSource() { return source; }
    public UUID getSourceQuoteRequestId() { return sourceQuoteRequestId; }
    public UUID getRequotedFromQuoteId() { return requotedFromQuoteId; }
    public UUID getRequotedFromOrderId() { return requotedFromOrderId; }
    public UUID getAmendsOrderId() { return amendsOrderId; }
    public String getStatus() { return status; }
    public int getBatchCount() { return batchCount; }
    public LocalDate getRequestedDeliveryDate() { return requestedDeliveryDate; }
    public List<LocalDate> getDeliveryDates() {
        return deliveryDates == null ? List.of() : List.of(deliveryDates);
    }
    public UUID getDeliveryAddressId() { return deliveryAddressId; }
    public String getRecipientName() { return recipientName; }
    public String getPhone() { return phone; }
    public String getLine1() { return line1; }
    public String getLine2() { return line2; }
    public String getWardCode() { return wardCode; }
    public String getWardName() { return wardName; }
    public String getProvinceCode() { return provinceCode; }
    public String getProvinceName() { return provinceName; }
    public String getCountryCode() { return countryCode; }
    public String getPostalCode() { return postalCode; }
    public BigDecimal getLatitude() { return latitude; }
    public BigDecimal getLongitude() { return longitude; }
    public String getGeoSource() { return geoSource; }
    public String getSalesNote() { return salesNote; }
    public String getBelowMoqNote() { return belowMoqNote; }
    public String getRevisionReason() { return revisionReason; }
    public UUID getConfirmedBy() { return confirmedBy; }
    public Instant getConfirmedAt() { return confirmedAt; }
    public Instant getRouteDueAt() { return routeDueAt; }
    public Instant getFeasibilityConfirmedAt() { return feasibilityConfirmedAt; }
    public UUID getFeasibilityConfirmedBy() { return feasibilityConfirmedBy; }
    public String getFeasibilityNote() { return feasibilityNote; }
    public String getFingerprint() { return fingerprint; }
    public Instant getRouteRemindedAt() { return routeRemindedAt; }
    public Instant getRouteOverdueNotifiedAt() { return routeOverdueNotifiedAt; }
    public Instant getCostDueAt() { return costDueAt; }
    public Instant getCostRemindedAt() { return costRemindedAt; }
    public Instant getCostOverdueNotifiedAt() { return costOverdueNotifiedAt; }
    public Instant getCostedAt() { return costedAt; }
    public UUID getCostedBy() { return costedBy; }
    public UUID getCostsReusedFromId() { return costsReusedFromId; }
    public Instant getQuotedAt() { return quotedAt; }
    public Instant getReturnedAt() { return returnedAt; }
    public UUID getReturnedBy() { return returnedBy; }
    public String getReturnedFrom() { return returnedFrom; }
    public String getReturnReason() { return returnReason; }
    public Instant getCancelledAt() { return cancelledAt; }
    public UUID getCancelledBy() { return cancelledBy; }
    public String getCancelReason() { return cancelReason; }
    public Instant getSupersededAt() { return supersededAt; }
    public UUID getSupersededById() { return supersededById; }
    public List<PricingRequestLineJpaEntity> getLines() { return Collections.unmodifiableList(lines); }
}
