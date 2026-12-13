package com.stockflow.design.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import com.stockflow.design.internal.domain.DesignSnapshotArtifact;
import com.stockflow.design.internal.domain.DesignSnapshotSourceFile;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * JPA mapping of an immutable confirmed design snapshot (table {@code design.design_snapshot}).
 *
 * <p>Once confirmed it is never edited — a change produces a new snapshot. Order
 * stores only this id + checksum, never a copy of the artifact.</p>
 *
 * <p>An approved customer's design also keeps its layout, the images it places and the template as it was
 * (kltn-docs 12 BR-08); its checksum then covers the layout and the images too
 * ({@link #checksumOf}). A snapshot of the staff workflow has none of them, and its checksum is computed as it always
 * was.</p>
 */
@Entity
@Table(name = "design_snapshot", schema = "design")
public class DesignSnapshotJpaEntity extends BaseEntity {

    @Column(name = "draft_id", nullable = false)
    private UUID draftId;

    @Column(name = "checksum", nullable = false, length = 128)
    private String checksum;

    @Column(name = "artifact_url", nullable = false, length = 500)
    private String artifactUrl;

    @Column(name = "confirmed_at", nullable = false)
    private Instant confirmedAt;

    @Column(name = "artifact_id", updatable = false)
    private UUID artifactId;
    @Column(name = "confirmed_by", updatable = false)
    private UUID confirmedBy;
    @Column(name = "spec", length = 4000, updatable = false)
    private String spec;
    @Column(name = "reviewed_by", updatable = false)
    private UUID reviewedBy;
    @Column(name = "review_notes", length = 2000, updatable = false)
    private String reviewNotes;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "artifact_manifest", nullable = false, updatable = false, columnDefinition = "jsonb")
    private List<DesignSnapshotArtifact> artifactManifest = List.of();
    @Column(name = "document", updatable = false, columnDefinition = "text")
    private String document;
    @Column(name = "document_checksum", updatable = false, length = 64)
    private String documentChecksum;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "assets", updatable = false, columnDefinition = "jsonb")
    private List<com.stockflow.design.internal.domain.DesignSnapshotAsset> assets;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "template", updatable = false, columnDefinition = "jsonb")
    private String template;
    /**
     * The design's source files as approved (task 4.3): empty for a snapshot of the staff workflow, and for one approved
     * before source files were kept ({@code ck_design_snapshot_source_files}). Not covered by {@link #checksumOf}: see
     * {@link DesignSnapshotSourceFile}.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "source_files", nullable = false, updatable = false, columnDefinition = "jsonb")
    private List<DesignSnapshotSourceFile> sourceFiles = List.of();

    /**
     * An approved customer's design (kltn-docs 12 §4.5): its files, its layout and the images it places, its source
     * files, and the template as it was approved on. {@code reviewer} is who approved it: the Production Coordinator,
     * the Sales Manager before V20261213000200. The customer's SKU issued for it names this snapshot, not the other way
     * round: the snapshot is written once.
     */
    @SuppressWarnings("java:S107")
    public static DesignSnapshotJpaEntity approved(UUID id, DesignDraftJpaEntity draft,
                                                   List<DesignArtifactJpaEntity> files, String document,
                                                   String documentChecksum,
                                                   List<com.stockflow.design.internal.domain.DesignSnapshotAsset> assets,
                                                   List<DesignSnapshotSourceFile> sourceFiles,
                                                   String template, UUID reviewer, Instant now) {
        List<DesignSnapshotArtifact> manifest = toManifest(files);
        var snapshot = new DesignSnapshotJpaEntity(id, draft.getId(), checksumOf(manifest, documentChecksum, assets),
                primary(files).storedFile().key(), now);
        snapshot.artifactId = primary(files).getId();
        snapshot.confirmedBy = reviewer;
        snapshot.reviewedBy = reviewer;
        snapshot.spec = draft.getSpec() == null ? "Approved design " + draft.getName() : draft.getSpec();
        snapshot.artifactManifest = manifest;
        snapshot.document = document;
        snapshot.documentChecksum = documentChecksum;
        snapshot.assets = List.copyOf(assets);
        snapshot.sourceFiles = List.copyOf(sourceFiles);
        snapshot.template = template;
        return snapshot;
    }

    public DesignSnapshotJpaEntity(UUID id, DesignDraftJpaEntity draft, DesignArtifactJpaEntity artifact,
                                   UUID actor, Instant now) {
        this(id, draft, List.of(artifact), actor, now);
    }

    public DesignSnapshotJpaEntity(UUID id, DesignDraftJpaEntity draft, List<DesignArtifactJpaEntity> artifacts,
                                   UUID actor, Instant now) {
        this(id, draft.getId(), manifestChecksum(toManifest(artifacts)), primary(artifacts).storedFile().key(), now);
        var primary = primary(artifacts);
        this.artifactId = primary.getId();
        this.confirmedBy = actor;
        this.spec = draft.getSpec();
        this.reviewedBy = draft.getReviewedBy();
        this.reviewNotes = draft.getReviewNotes();
        this.artifactManifest = toManifest(artifacts);
    }
    public UUID getArtifactId() { return artifactId; }
    public UUID getConfirmedBy() { return confirmedBy; }
    public String getSpec() { return spec; }
    public List<DesignSnapshotArtifact> getArtifactManifest() { return List.copyOf(artifactManifest); }
    public String getDocument() { return document; }
    public String getDocumentChecksum() { return documentChecksum; }
    public List<com.stockflow.design.internal.domain.DesignSnapshotAsset> getAssets() {
        return assets == null ? null : List.copyOf(assets);
    }
    public String getTemplate() { return template; }
    public List<DesignSnapshotSourceFile> getSourceFiles() {
        return sourceFiles == null ? List.of() : List.copyOf(sourceFiles);
    }

    protected DesignSnapshotJpaEntity() {
    }

    public DesignSnapshotJpaEntity(UUID id, UUID draftId, String checksum, String artifactUrl,
                                   Instant confirmedAt) {
        super(id);
        this.draftId = draftId;
        this.checksum = checksum;
        this.artifactUrl = artifactUrl;
        this.confirmedAt = confirmedAt;
    }

    public UUID getDraftId() { return draftId; }
    public String getChecksum() { return checksum; }
    public String getArtifactUrl() { return artifactUrl; }
    public Instant getConfirmedAt() { return confirmedAt; }

    public static String manifestChecksum(List<DesignSnapshotArtifact> manifest) {
        return checksumOf(manifest, null, List.of());
    }

    /**
     * The snapshot's checksum: a {@code ROLE:artifactId:checksum} line per file, by role; then, for a customer's
     * design, {@code DESIGN_DOCUMENT:<layout checksum>} and a {@code DESIGN_ASSET:<id>:<checksum>} line per image, by
     * id. Without a layout the extra lines are absent, so a snapshot of the staff workflow keeps the checksum it was
     * confirmed with.
     */
    public static String checksumOf(List<DesignSnapshotArtifact> manifest, String documentChecksum,
                                    List<com.stockflow.design.internal.domain.DesignSnapshotAsset> assets) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            manifest.stream().sorted(Comparator.comparing(value -> value.role().name())).forEach(value -> {
                digest.update(value.role().name().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update((byte) ':');
                digest.update(value.artifactId().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update((byte) ':');
                digest.update(value.checksum().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                digest.update((byte) '\n');
            });
            if (documentChecksum != null) {
                digest.update(("DESIGN_DOCUMENT:" + documentChecksum + "\n")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                assets.stream().sorted(Comparator.comparing(asset -> asset.assetId().toString())).forEach(asset ->
                        digest.update(("DESIGN_ASSET:" + asset.assetId() + ":" + asset.checksum() + "\n")
                                .getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static List<DesignSnapshotArtifact> toManifest(List<DesignArtifactJpaEntity> artifacts) {
        if (artifacts == null || artifacts.isEmpty()) { throw new IllegalArgumentException("A snapshot needs an artifact manifest"); }
        return artifacts.stream().map(value -> {
            var file = value.storedFile();
            return new DesignSnapshotArtifact(value.getId(), value.getRole(), file.key(), file.originalName(),
                    file.contentType(), file.sizeBytes(), value.getChecksum());
        }).sorted(Comparator.comparing(value -> value.role().name())).toList();
    }

    private static DesignArtifactJpaEntity primary(List<DesignArtifactJpaEntity> artifacts) {
        return artifacts.stream().filter(value -> value.getRole() == com.stockflow.design.api.DesignArtifactRole.CUSTOMER_PREVIEW)
                .findFirst().orElseThrow(() -> new IllegalArgumentException("A customer preview is required"));
    }
}
