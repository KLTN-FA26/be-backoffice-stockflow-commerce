package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.AttributeOverrides;
import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code ordering.order_address_change} (V20261204006110, WF04 G2): every change of an order's delivery address by Sales
 * before its first carton was labelled (kltn-docs 17 §4.7, BR-16) - who, when, at what status, from what to what.
 * Append-only, the order's history of its address.
 *
 * <p>Since V20270131000310 (HOP-DONG-API-2 AC) a change made after the contract was signed carries the customer's
 * consent (a file or a chat message of theirs), Sales' note and the shipping surcharge agreed, before VAT, with its VAT
 * as the order's shipping fee line takes it and the fee item that collects both.</p>
 */
@Entity
@Table(name = "order_address_change", schema = "ordering")
public class OrderAddressChangeJpaEntity extends BaseEntity {

    @Column(name = "order_id", nullable = false, updatable = false) private UUID orderId;
    @Column(name = "order_status", nullable = false, updatable = false, length = 32) private String orderStatus;

    @Embedded
    @AttributeOverrides({
            @AttributeOverride(name = "recipientName", column = @Column(name = "previous_recipient_name", length = 200, updatable = false)),
            @AttributeOverride(name = "phone", column = @Column(name = "previous_phone", length = 32, updatable = false)),
            @AttributeOverride(name = "line1", column = @Column(name = "previous_line1", length = 255, updatable = false)),
            @AttributeOverride(name = "line2", column = @Column(name = "previous_line2", length = 255, updatable = false)),
            @AttributeOverride(name = "wardCode", column = @Column(name = "previous_ward_code", length = 20, updatable = false)),
            @AttributeOverride(name = "wardName", column = @Column(name = "previous_ward_name", length = 120, updatable = false)),
            @AttributeOverride(name = "provinceCode", column = @Column(name = "previous_province_code", length = 20, updatable = false)),
            @AttributeOverride(name = "provinceName", column = @Column(name = "previous_province_name", length = 120, updatable = false)),
            @AttributeOverride(name = "countryCode", column = @Column(name = "previous_country_code", length = 2, updatable = false)),
            @AttributeOverride(name = "postalCode", column = @Column(name = "previous_postal_code", length = 20, updatable = false)),
            @AttributeOverride(name = "latitude", column = @Column(name = "previous_latitude", precision = 9, scale = 6, updatable = false)),
            @AttributeOverride(name = "longitude", column = @Column(name = "previous_longitude", precision = 9, scale = 6, updatable = false)),
            @AttributeOverride(name = "geoSource", column = @Column(name = "previous_geo_source", length = 16, updatable = false))
    })
    private OrderAddressJpaEmbeddable previousAddress;

    @Embedded
    @AttributeOverrides({
            @AttributeOverride(name = "recipientName", column = @Column(name = "new_recipient_name", length = 200, updatable = false)),
            @AttributeOverride(name = "phone", column = @Column(name = "new_phone", length = 32, updatable = false)),
            @AttributeOverride(name = "line1", column = @Column(name = "new_line1", length = 255, updatable = false)),
            @AttributeOverride(name = "line2", column = @Column(name = "new_line2", length = 255, updatable = false)),
            @AttributeOverride(name = "wardCode", column = @Column(name = "new_ward_code", length = 20, updatable = false)),
            @AttributeOverride(name = "wardName", column = @Column(name = "new_ward_name", length = 120, updatable = false)),
            @AttributeOverride(name = "provinceCode", column = @Column(name = "new_province_code", length = 20, updatable = false)),
            @AttributeOverride(name = "provinceName", column = @Column(name = "new_province_name", length = 120, updatable = false)),
            @AttributeOverride(name = "countryCode", column = @Column(name = "new_country_code", length = 2, updatable = false)),
            @AttributeOverride(name = "postalCode", column = @Column(name = "new_postal_code", length = 20, updatable = false)),
            @AttributeOverride(name = "latitude", column = @Column(name = "new_latitude", precision = 9, scale = 6, updatable = false)),
            @AttributeOverride(name = "longitude", column = @Column(name = "new_longitude", precision = 9, scale = 6, updatable = false)),
            @AttributeOverride(name = "geoSource", column = @Column(name = "new_geo_source", length = 16, updatable = false))
    })
    private OrderAddressJpaEmbeddable newAddress;

    @Column(name = "changed_by", nullable = false, updatable = false) private UUID changedBy;
    @Column(name = "changed_at", nullable = false, updatable = false) private Instant changedAt;

    @Column(name = "contract_signed", nullable = false, updatable = false) private boolean contractSigned;
    @Column(name = "note", length = 1000, updatable = false) private String note;
    @Column(name = "evidence_file_key", length = 512, updatable = false) private String evidenceFileKey;
    @Column(name = "evidence_file_name", length = 255, updatable = false) private String evidenceFileName;
    @Column(name = "evidence_message_id", updatable = false) private UUID evidenceMessageId;
    @Column(name = "surcharge", precision = 19, scale = 4, updatable = false) private BigDecimal surcharge;
    @Column(name = "surcharge_tax_rate", precision = 5, scale = 2, updatable = false) private BigDecimal surchargeTaxRate;
    @Column(name = "surcharge_tax_amount", precision = 19, scale = 4, updatable = false)
    private BigDecimal surchargeTaxAmount;
    @Column(name = "fee_installment_id", updatable = false) private UUID feeInstallmentId;
    /**
     * Owner decision 18/12/2026: the surcharge of a change after signing is entered by the Accountant, once, later; these
     * and the surcharge columns are then written by {@code OrderAddressChangeJpaRepository.enterSurcharge}, never by an
     * entity update ({@code tg_order_address_change_surcharge_entry}).
     */
    @Column(name = "surcharge_entered_at", updatable = false) private Instant surchargeEnteredAt;
    @Column(name = "surcharge_entered_by", updatable = false) private UUID surchargeEnteredBy;

    protected OrderAddressChangeJpaEntity() {
    }

    public OrderAddressChangeJpaEntity(UUID id, UUID orderId, String orderStatus,
                                       OrderAddressJpaEmbeddable previousAddress, OrderAddressJpaEmbeddable newAddress,
                                       UUID changedBy, Instant changedAt) {
        super(id);
        this.orderId = orderId;
        this.orderStatus = orderStatus;
        this.previousAddress = previousAddress;
        this.newAddress = newAddress;
        this.changedBy = changedBy;
        this.changedAt = changedAt;
    }

    /**
     * A change made after the contract was signed (AC): the consent, the note and the surcharge with its VAT and fee
     * item ({@code ck_order_address_change_*} hold the shapes).
     */
    public OrderAddressChangeJpaEntity(UUID id, UUID orderId, String orderStatus,
                                       OrderAddressJpaEmbeddable previousAddress, OrderAddressJpaEmbeddable newAddress,
                                       UUID changedBy, Instant changedAt, boolean contractSigned, String note,
                                       String evidenceFileKey, String evidenceFileName, UUID evidenceMessageId,
                                       BigDecimal surcharge, BigDecimal surchargeTaxRate, BigDecimal surchargeTaxAmount,
                                       UUID feeInstallmentId) {
        this(id, orderId, orderStatus, previousAddress, newAddress, changedBy, changedAt);
        this.contractSigned = contractSigned;
        this.note = note;
        this.evidenceFileKey = evidenceFileKey;
        this.evidenceFileName = evidenceFileName;
        this.evidenceMessageId = evidenceMessageId;
        this.surcharge = surcharge;
        this.surchargeTaxRate = surchargeTaxRate;
        this.surchargeTaxAmount = surchargeTaxAmount;
        this.feeInstallmentId = feeInstallmentId;
    }

    public UUID getOrderId() { return orderId; }
    public String getOrderStatus() { return orderStatus; }
    public OrderAddressJpaEmbeddable getPreviousAddress() { return previousAddress; }
    public OrderAddressJpaEmbeddable getNewAddress() { return newAddress; }
    public UUID getChangedBy() { return changedBy; }
    public Instant getChangedAt() { return changedAt; }
    public boolean isContractSigned() { return contractSigned; }
    public String getNote() { return note; }
    public String getEvidenceFileKey() { return evidenceFileKey; }
    public String getEvidenceFileName() { return evidenceFileName; }
    public UUID getEvidenceMessageId() { return evidenceMessageId; }
    public BigDecimal getSurcharge() { return surcharge; }
    public BigDecimal getSurchargeTaxRate() { return surchargeTaxRate; }
    public BigDecimal getSurchargeTaxAmount() { return surchargeTaxAmount; }
    public UUID getFeeInstallmentId() { return feeInstallmentId; }
    public Instant getSurchargeEnteredAt() { return surchargeEnteredAt; }
    public UUID getSurchargeEnteredBy() { return surchargeEnteredBy; }

    /** A change after signing whose surcharge the Accountant has still to enter (owner decision 18/12/2026). */
    public boolean surchargePending() { return contractSigned && surchargeEnteredAt == null; }
}
