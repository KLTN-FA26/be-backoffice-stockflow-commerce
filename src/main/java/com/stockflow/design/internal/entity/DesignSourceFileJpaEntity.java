package com.stockflow.design.internal.entity;

import com.stockflow.design.internal.domain.SourceFileFormat;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

/**
 * {@code design.design_source_file}: the vector original of a customer's artwork attached to their design (task 4.3),
 * stored as uploaded. Keyed by the design and the file, as {@link DesignAssetJpaEntity}, so a revision holds the same
 * file under the same id as its source. Append-only in the table ({@code tg_design_source_file_append_only}): every
 * column is insert-only here, so Hibernate never writes an UPDATE the trigger would refuse.
 *
 * <p>{@link Persistable} with an explicit new flag: with an assigned key Spring Data would otherwise merge - a SELECT
 * before every INSERT.</p>
 */
@Entity
@Table(name = "design_source_file", schema = "design")
@IdClass(DesignSourceFileJpaEntity.Key.class)
public class DesignSourceFileJpaEntity implements Persistable<DesignSourceFileJpaEntity.Key> {

    /** The table's key: the design and the file. */
    public static class Key implements Serializable {
        private UUID draftId;
        private UUID id;

        protected Key() {
        }

        public Key(UUID draftId, UUID id) {
            this.draftId = draftId;
            this.id = id;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(draftId, key.draftId) && Objects.equals(id, key.id);
        }

        @Override
        public int hashCode() {
            return Objects.hash(draftId, id);
        }
    }

    @Id
    @Column(name = "draft_id", nullable = false, updatable = false)
    private UUID draftId;

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "asset_id", updatable = false)
    private UUID assetId;

    @Enumerated(EnumType.STRING)
    @Column(name = "format", nullable = false, updatable = false, length = 8)
    private SourceFileFormat format;

    @Column(name = "storage_key", nullable = false, updatable = false, length = 500)
    private String storageKey;

    @Column(name = "original_name", nullable = false, updatable = false, length = 255)
    private String originalName;

    @Column(name = "content_type", nullable = false, updatable = false, length = 100)
    private String contentType;

    @Column(name = "size_bytes", nullable = false, updatable = false)
    private long sizeBytes;

    @Column(name = "checksum", nullable = false, updatable = false, length = 64)
    private String checksum;

    @Column(name = "upload_key", updatable = false, length = 300)
    private String uploadKey;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "created_by", updatable = false, length = 100)
    private String createdBy;

    @Transient
    private boolean fresh;

    protected DesignSourceFileJpaEntity() {
    }

    @SuppressWarnings("java:S107")
    public DesignSourceFileJpaEntity(UUID draftId, UUID id, UUID assetId, SourceFileFormat format, String storageKey,
                                     String originalName, long sizeBytes, String checksum, String uploadKey,
                                     Instant createdAt, String createdBy) {
        this.draftId = draftId;
        this.id = id;
        this.assetId = assetId;
        this.format = format;
        this.storageKey = storageKey;
        this.originalName = originalName;
        this.contentType = format.contentType();
        this.sizeBytes = sizeBytes;
        this.checksum = checksum;
        this.uploadKey = uploadKey;
        this.createdAt = createdAt;
        this.createdBy = createdBy;
        this.fresh = true;
    }

    @PostLoad
    @PostPersist
    void stored() {
        fresh = false;
    }

    @Override
    public Key getId() { return new Key(draftId, id); }

    @Override
    public boolean isNew() { return fresh; }

    public UUID getDraftId() { return draftId; }
    public UUID getSourceFileId() { return id; }
    public UUID getAssetId() { return assetId; }
    public SourceFileFormat getFormat() { return format; }
    public String getStorageKey() { return storageKey; }
    public String getOriginalName() { return originalName; }
    public String getContentType() { return contentType; }
    public long getSizeBytes() { return sizeBytes; }
    public String getChecksum() { return checksum; }
    public String getUploadKey() { return uploadKey; }
    public Instant getCreatedAt() { return createdAt; }
}
