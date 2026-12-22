package com.stockflow.customer.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.util.UUID;

/** Row of {@code customer.customer_contact}. */
@Entity
@Table(name = "customer_contact", schema = "customer")
public class CustomerContactJpaEntity extends BaseEntity {

    @Column(name = "customer_id", nullable = false, updatable = false)
    private UUID customerId;

    @Column(name = "full_name", nullable = false, length = 200)
    private String fullName;

    @Column(name = "job_title", length = 100)
    private String jobTitle;

    @Column(name = "phone", length = 32)
    private String phone;

    @Column(name = "email", length = 320)
    private String email;

    @Column(name = "note", length = 1000)
    private String note;

    @Column(name = "is_primary", nullable = false)
    private boolean primary;

    protected CustomerContactJpaEntity() {
    }

    public CustomerContactJpaEntity(UUID id, UUID customerId) {
        super(id);
        this.customerId = customerId;
    }

    public void apply(String fullName, String jobTitle, String phone, String email, String note, boolean primary) {
        this.fullName = fullName;
        this.jobTitle = jobTitle;
        this.phone = phone;
        this.email = email;
        this.note = note;
        this.primary = primary;
    }

    public UUID getCustomerId() { return customerId; }
    public String getFullName() { return fullName; }
    public String getJobTitle() { return jobTitle; }
    public String getPhone() { return phone; }
    public String getEmail() { return email; }
    public String getNote() { return note; }
    public boolean isPrimary() { return primary; }
}
