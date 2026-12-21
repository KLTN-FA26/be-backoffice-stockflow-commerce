package com.stockflow.order.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.order.internal.domain.Producer;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import org.hibernate.annotations.BatchSize;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * {@code ordering.producer} (4A-1): the code is written once; the rest is the coordinator's to edit. The print methods
 * it declares are {@code ordering.producer_print_method} rows (task 3.5), each with the minimum order quantity and lead
 * time it states for the method, part of the producer and written under its version.
 */
@Entity
@Table(name = "producer", schema = "ordering")
public class ProducerJpaEntity extends BaseEntity {

    @Column(name = "code", nullable = false, updatable = false, length = 32)
    private String code;

    @Column(name = "name", nullable = false, length = 200)
    private String name;

    @Column(name = "contact_name", length = 200)
    private String contactName;

    @Column(name = "contact_phone", length = 32)
    private String contactPhone;

    @Column(name = "email", length = 254)
    private String email;

    @Enumerated(EnumType.STRING)
    @Column(name = "channel", nullable = false, length = 16)
    private Producer.Channel channel;

    @Column(name = "standard_lead_days", nullable = false)
    private int standardLeadDays;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private Producer.Status status;

    @Column(name = "note", length = 500)
    private String note;

    /** V20270421000220: where it prints; null for producers registered before it was asked. */
    @Column(name = "address", length = 500)
    private String address;

    /** V20270421009300: the address's point as picked with Goong; both or neither, only with an address. */
    @Column(name = "latitude", precision = 9, scale = 6)
    private BigDecimal latitude;

    @Column(name = "longitude", precision = 9, scale = 6)
    private BigDecimal longitude;

    /**
     * Lazy, and fetched for up to 50 producers in one statement: a page of the catalogue reads them all without a query
     * per producer.
     */
    @ElementCollection(fetch = FetchType.LAZY)
    @CollectionTable(name = "producer_print_method", schema = "ordering",
            joinColumns = @JoinColumn(name = "producer_id"))
    @BatchSize(size = 50)
    private List<ProducerPrintMethodJpaEmbeddable> printMethods = new ArrayList<>();

    protected ProducerJpaEntity() {
    }

    public ProducerJpaEntity(UUID id, String code) {
        super(id);
        this.code = code;
    }

    public void apply(String name, String contactName, String contactPhone, String email, Producer.Channel channel,
                      int standardLeadDays, Producer.Status status, String note) {
        this.name = name;
        this.contactName = contactName;
        this.contactPhone = contactPhone;
        this.email = email;
        this.channel = channel;
        this.standardLeadDays = standardLeadDays;
        this.status = status;
        this.note = note;
    }

    /**
     * Replaces the declared print methods and their figures when they differ. A change of them alone also touches the row at
     * {@code at}: the version then moves (a second editor holding the old one must not overwrite the set silently) and
     * the producer lists as changed, which a change of the child rows alone would do neither of.
     */
    public void declarePrintMethods(List<ProducerPrintMethodJpaEmbeddable> methods, Instant at) {
        if (new java.util.HashSet<>(printMethods).equals(new java.util.HashSet<>(methods))) {
            return;
        }
        printMethods.clear();
        printMethods.addAll(methods);
        if (!isNew()) {
            touch(at);
        }
    }

    public String getCode() { return code; }
    public String getName() { return name; }
    public String getContactName() { return contactName; }
    public String getContactPhone() { return contactPhone; }
    public String getEmail() { return email; }
    public Producer.Channel getChannel() { return channel; }
    public int getStandardLeadDays() { return standardLeadDays; }
    public Producer.Status getStatus() { return status; }
    public String getNote() { return note; }
    public String getAddress() { return address; }

    public BigDecimal getLatitude() { return latitude; }
    public BigDecimal getLongitude() { return longitude; }

    /** The producer's address (never blank, {@code ck_producer_address}) and its point (both or neither). */
    public void applyAddress(String address, BigDecimal latitude, BigDecimal longitude) {
        this.address = address;
        this.latitude = latitude;
        this.longitude = longitude;
    }
    public List<ProducerPrintMethodJpaEmbeddable> getPrintMethods() { return printMethods; }
}
