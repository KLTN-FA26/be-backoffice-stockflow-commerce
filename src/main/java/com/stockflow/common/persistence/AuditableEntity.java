package com.stockflow.common.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.MappedSuperclass;
import org.hibernate.annotations.Formula;
import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedBy;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.Instant;

/**
 * Base class carrying the four audit columns every business table needs.
 *
 * <p>BRD 3.19.3 asks for a "comprehensive audit log for all entities". Filling these by hand in
 * every service guarantees somebody forgets; Spring Data's auditing listener fills them from the
 * security context instead, so the answer to "who changed this row and when" is always there.</p>
 *
 * <p>The corresponding columns must exist in the migration:</p>
 * <pre>
 * created_at       TIMESTAMPTZ NOT NULL,
 * created_by       VARCHAR(100),
 * last_modified_at TIMESTAMPTZ,
 * last_modified_by VARCHAR(100)
 * </pre>
 */
@MappedSuperclass
@EntityListeners(AuditingEntityListener.class)
public abstract class AuditableEntity {

    /** The sort property of {@link #modifiedOrCreatedAt}; the name a Spring Data {@code Sort} refers to it by. */
    public static final String UPDATED_SORT = "modifiedOrCreatedAt";

    /**
     * What a <b>native</b> query that returns this entity must select, beside its own columns: Hibernate reads the
     * {@link #modifiedOrCreatedAt} formula from the result set by name, and a native {@code SELECT *} has no such column -
     * the read fails with "column modifiedOrCreatedAt was not found". JPQL and Criteria queries need nothing: Hibernate
     * writes the formula itself. {@code ArchitectureTest} fails a native entity query that leaves it out.
     */
    public static final String UPDATED_COLUMN = "coalesce(last_modified_at, created_at) AS \"modifiedOrCreatedAt\"";

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @CreatedBy
    @Column(name = "created_by", length = 100, updatable = false)
    private String createdBy;

    @LastModifiedDate
    @Column(name = "last_modified_at")
    private Instant lastModifiedAt;

    @LastModifiedBy
    @Column(name = "last_modified_by", length = 100)
    private String lastModifiedBy;

    /**
     * When the row last changed, falling back to when it was created: {@code last_modified_at} is nullable, and a row
     * written by a script or a migration never had it set. A list sorted by the bare column would put those rows first
     * (PostgreSQL sorts NULL as the largest value, so descending starts with them); sorted by this one, they sit where
     * their creation puts them. Read-only - Hibernate renders the expression into SELECT and ORDER BY and never writes
     * it - and never exposed: it is the sort key behind {@link #UPDATED_SORT}, which {@code SortWhitelist} uses for the
     * default order of every list (owner decision SORT-COL-0303).
     */
    @Formula("coalesce(last_modified_at, created_at)")
    private Instant modifiedOrCreatedAt;

    /**
     * Marks the row as changed at {@code at} although none of its own columns did: something an observer sees as part
     * of it moved (a shipment, a line, a payment). Auditing only stamps {@code last_modified_at} when Hibernate finds the
     * entity dirty, and a change to a child row never does - without this, "newest change first" would not list a row
     * whose only news is below it. Never moves the stamp back.
     */
    protected void touch(Instant at) {
        if (at != null && (lastModifiedAt == null || at.isAfter(lastModifiedAt))) {
            lastModifiedAt = at;
        }
    }

    public Instant getCreatedAt() { return createdAt; }
    public String getCreatedBy() { return createdBy; }
    public Instant getLastModifiedAt() { return lastModifiedAt; }
    public String getLastModifiedBy() { return lastModifiedBy; }
}
