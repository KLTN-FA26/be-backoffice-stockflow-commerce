package com.stockflow.design.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.common.storage.StoredFile;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import com.stockflow.design.api.DesignArtifactRole;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;

/** No mutation methods: replacement inserts another revision. */
@Entity
@Table(name = "design_artifact", schema = "design")
public class DesignArtifactJpaEntity extends BaseEntity {
    @Column(name = "draft_id", nullable = false, updatable = false)
    private UUID draftId;
    @Column(name = "storage_key", nullable = false, updatable = false, length = 500)
    private String storageKey;
    @Column(name = "original_name", nullable = false, updatable = false, length = 255)
    private String originalName;
    @Column(name = "content_type", nullable = false, updatable = false, length = 100)
    private String contentType;
    @Column(name = "size_bytes", nullable = false, updatable = false)
    private long sizeBytes;
    @Column(name = "stored_at", nullable = false, updatable = false)
    private Instant storedAt;
    @Column(name = "checksum", nullable = false, updatable = false, length = 64)
    private String checksum;
    @Enumerated(EnumType.STRING)
    @Column(name = "artifact_role", nullable = false, updatable = false, length = 40)
    private DesignArtifactRole role = DesignArtifactRole.CUSTOMER_PREVIEW;

    @Column(name = "upload_key", length = 400, updatable = false)
    private String uploadKey;
    public String getUploadKey() { return uploadKey; }
    public void setUploadKey(String value) { uploadKey = value; }
    /** The SHA-256 of the canonical layout the file was rendered from; null for a file of the staff workflow. */
    @Column(name = "document_checksum", updatable = false, length = 64)
    private String documentChecksum;
    /**
     * The print version ({@code PrintConfig#printVersion}) of the template the file was drawn on; null exactly when
     * {@code documentChecksum} is. The column keeps its name: until V20261212000100 it held the template's
     * optimistic-lock version, which that migration copied into the print version, so old rows mean the same.
     */
    @Column(name = "template_version", updatable = false)
    private Long templateVersion;
    /**
     * {@code product.print_rule_fingerprint} of the effective print rule the file was rendered under; null exactly when
     * {@code documentChecksum} is ({@code ck_design_artifact_rendered_from}). A file drawn by the server at approval
     * carries the fingerprint of the rule frozen into the snapshot.
     */
    @Column(name = "print_rule_fingerprint", updatable = false, length = 64)
    private String printRuleFingerprint;
    public String getDocumentChecksum() { return documentChecksum; }
    public Long getTemplateVersion() { return templateVersion; }
    public String getPrintRuleFingerprint() { return printRuleFingerprint; }

    /**
     * What a file rendered from a layout was drawn on: the layout, the template's print version and the print rule.
     * All three or none - a file of the staff workflow has none.
     */
    public void renderedFrom(String layoutChecksum, Long version, String ruleFingerprint) {
        if ((layoutChecksum == null) != (version == null) || (layoutChecksum == null) != (ruleFingerprint == null)) {
            throw new IllegalArgumentException("A rendered file names its layout, template version and print rule");
        }
        documentChecksum = layoutChecksum;
        templateVersion = version;
        printRuleFingerprint = ruleFingerprint;
    }

    protected DesignArtifactJpaEntity() { }

    public DesignArtifactJpaEntity(UUID id, UUID draftId, StoredFile file, String checksum) {
        this(id, draftId, DesignArtifactRole.CUSTOMER_PREVIEW, file, checksum);
    }

    public DesignArtifactJpaEntity(UUID id, UUID draftId, DesignArtifactRole role, StoredFile file, String checksum) {
        super(id);
        this.draftId = draftId;
        this.role = role;
        this.storageKey = file.key();
        this.originalName = file.originalName();
        this.contentType = file.contentType();
        this.sizeBytes = file.sizeBytes();
        this.storedAt = file.storedAt();
        this.checksum = checksum;
    }

    public UUID getDraftId() { return draftId; }
    public DesignArtifactRole getRole() { return role; }
    public String getChecksum() { return checksum; }
    public StoredFile storedFile() {
        return new StoredFile(storageKey, originalName, contentType, sizeBytes, storedAt);
    }
}
