package com.stockflow.design.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.idempotency.IdempotencyKeys;
import com.stockflow.common.storage.BufferedUpload;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.StorageException;
import com.stockflow.design.internal.domain.CustomerDesignRules;
import com.stockflow.design.internal.domain.DesignReadRights;
import com.stockflow.design.internal.domain.DesignSnapshotSourceFile;
import com.stockflow.design.internal.domain.SourceFileFormat;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignSourceFileJpaEntity;
import com.stockflow.design.internal.repository.DesignAssetJpaRepository;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.design.internal.repository.DesignSourceFileJpaRepository;
import jakarta.persistence.EntityManager;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * The source files a customer attaches to their design (design and print plan 2026-12-12, task 4.3): the vector original
 * of their artwork - AI, PDF, EPS, SVG or CDR - stored as uploaded, scanned, never rendered, only downloaded. The image
 * placed on the template is still an uploaded image ({@link DesignAssetService}); a source file may name the one drawn
 * from it ({@code assetId}, an SVG the browser turned into a PNG).
 *
 * <p>Shaped as {@link DesignAssetService}: the file is recognised (extension and first bytes, {@link SourceFileFormat}),
 * scanned and stored with no transaction and no lock held, and a short transaction locks the design, checks again what
 * may have changed meanwhile - its status, the file count - and records the file. Only a draft takes files (kltn-docs
 * 12 BR-07, BR-08), at most {@value #MAX_SOURCE_FILES} a design; none is ever removed (the table is append-only, as the
 * images' is), so a file uploaded by mistake simply stays unused. An upload does not move the design's version.</p>
 *
 * <p>Only the design's owner adds files; whoever reads the design reads and downloads them
 * ({@link CustomerDesignRules#requireReader}): the owner, the Production Coordinator while it waits for review or once
 * approved, the sales staff while a quote request on it is open. The approval freezes the list into the snapshot
 * ({@link #frozen}).</p>
 */
@Service
@Transactional
public class DesignSourceFileService {

    /**
     * Source files a design holds: a logo's original in a few formats and a few revisions of it, few enough to list in
     * one page and to attach to a producer's mail.
     */
    static final int MAX_SOURCE_FILES = 20;

    private final DesignDraftJpaRepository drafts;
    private final DesignSourceFileJpaRepository sourceFiles;
    private final DesignAssetJpaRepository assets;
    private final FileTransfers files;
    private final TransactionOperations tx;
    private final EntityManager entityManager;
    private final Clock clock;

    public DesignSourceFileService(DesignDraftJpaRepository drafts, DesignSourceFileJpaRepository sourceFiles,
                                   DesignAssetJpaRepository assets, FileTransfers files, TransactionOperations tx,
                                   EntityManager entityManager, Clock clock) {
        this.drafts = drafts;
        this.sourceFiles = sourceFiles;
        this.assets = assets;
        this.files = files;
        this.tx = tx;
        this.entityManager = entityManager;
        this.clock = clock;
    }

    /** A source file of a design, as the studio and the back office list it. */
    public record SourceFileView(UUID sourceFileId, UUID designId, UUID assetId, SourceFileFormat format,
                                 String originalName, String contentType, long sizeBytes, String checksum,
                                 Instant storedAt) {
    }

    /**
     * Not transactional itself; see the class javadoc. With an {@code Idempotency-Key}, a repeat of an upload that
     * already succeeded answers with the file it made, before anything is scanned or stored; the same key with a
     * different file is {@code IDEMPOTENCY_KEY_REUSED}.
     *
     * @param assetId the design's image drawn from this file, or null
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design", resourceId = "#designId")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public SourceFileView upload(UUID designId, UUID userId, FileUpload upload, UUID assetId, String requestKey) {
        // ":source:key:" keeps a client's key apart from an image upload's.
        String key = requestKey == null ? null : userId + ":source:key:" + IdempotencyKeys.validate(requestKey);
        Optional<DesignSourceFileJpaEntity> replay = tx.execute(status -> admit(designId, userId, key, assetId));
        try (var content = new BufferedInputStream(upload.content(), SourceFileFormat.HEAD_BYTES)) {
            content.mark(SourceFileFormat.HEAD_BYTES);
            byte[] head = content.readNBytes(SourceFileFormat.HEAD_BYTES);
            content.reset();
            SourceFileFormat format = SourceFileFormat.of(upload.originalName(), head);
            // Stored under the type of the format recognised, never the browser's guess (SourceFileFormat).
            var recognised = new FileUpload(upload.originalName(), format.contentType(), upload.sizeBytes(), content);
            if (replay.isPresent()) {
                try (var buffered = BufferedUpload.read(FileCategory.DESIGN_SOURCE, recognised)) {
                    return replayed(view(replay.get()), buffered.checksum(), recognised, assetId);
                }
            }
            try (PreparedFiles prepared = files.prepare(FileCategory.DESIGN_SOURCE, recognised)) {
                return attach(designId, userId, key, assetId, format, prepared, recognised);
            }
        } catch (IOException ex) {
            throw new StorageException("Could not read the uploaded source file", ex);
        }
    }

    /** The design's source files, newest first; to whoever reads the design. */
    @Transactional(readOnly = true)
    public List<SourceFileView> list(UUID designId, UUID userId, DesignReadRights rights) {
        readable(designId, userId, rights);
        return sourceFiles.findByDraftIdOrderByCreatedAtDescIdDesc(designId).stream()
                .map(DesignSourceFileService::view).toList();
    }

    /**
     * A link that saves the file under the name it was uploaded with, as an attachment - never shown inline: an SVG or
     * a PDF is the customer's file, opened in the program that edits it, never in the page.
     */
    @Transactional(readOnly = true)
    public DownloadLink download(UUID designId, UUID sourceFileId, UUID userId, DesignReadRights rights) {
        readable(designId, userId, rights);
        DesignSourceFileJpaEntity file = sourceFiles.findByDraftIdAndId(designId, sourceFileId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return files.downloadLink(file.getStorageKey(), file.getOriginalName());
    }

    /**
     * The design's source files as its snapshot freezes them, by id: read by the approval under the design's lock, so
     * the list is the one approved - a draft takes no file once it waits for review.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<DesignSnapshotSourceFile> frozen(UUID designId) {
        return sourceFiles.findByDraftIdOrderByCreatedAtDescIdDesc(designId).stream()
                .map(file -> new DesignSnapshotSourceFile(file.getSourceFileId(), file.getAssetId(), file.getFormat(),
                        file.getStorageKey(), file.getOriginalName(), file.getContentType(), file.getSizeBytes(),
                        file.getChecksum()))
                .sorted(Comparator.comparing(file -> file.sourceFileId().toString()))
                .toList();
    }

    /** Without a lock: the file this key made already, or - when none - a draft of the caller's with room. */
    private Optional<DesignSourceFileJpaEntity> admit(UUID designId, UUID userId, String key, UUID assetId) {
        DesignDraftJpaEntity draft = ownDesign(designId, userId, false);
        Optional<DesignSourceFileJpaEntity> replay = key == null ? Optional.empty()
                : sourceFiles.findByDraftIdAndUploadKey(designId, key);
        if (replay.isEmpty()) {
            requireWritable(draft, assetId);
        }
        return replay;
    }

    /**
     * The short transaction: lock the design, check again, record the file - or answer with what the same request
     * made meanwhile. The checks are repeated because the scan took time: the design may have been submitted, other
     * uploads may have filled it.
     */
    private SourceFileView attach(UUID designId, UUID userId, String key, UUID assetId, SourceFileFormat format,
                                  PreparedFiles prepared, FileUpload upload) {
        PreparedFiles.PreparedFile file = prepared.single();
        return tx.execute(status -> {
            DesignDraftJpaEntity draft = ownDesign(designId, userId, true);
            Optional<DesignSourceFileJpaEntity> raced = key == null ? Optional.empty()
                    : sourceFiles.findByDraftIdAndUploadKey(designId, key);
            if (raced.isPresent()) {
                // The same request committed while this one was scanning: answer with it and keep nothing of ours.
                return replayed(view(raced.get()), file.sha256(), upload, assetId);
            }
            requireWritable(draft, assetId);
            var row = new DesignSourceFileJpaEntity(designId, Identifiers.newId(), assetId, format, file.file().key(),
                    file.file().originalName(), file.file().sizeBytes(), file.sha256(), key, clock.instant(),
                    userId.toString());
            sourceFiles.saveAndFlush(row);
            prepared.adopt();
            return view(row);
        });
    }

    /** A draft with room, and the image named - if any - one of its own. */
    private void requireWritable(DesignDraftJpaEntity draft, UUID assetId) {
        CustomerDesignRules.requireDraft(draft.getStatus());
        if (sourceFiles.countByDraftId(draft.getId()) >= MAX_SOURCE_FILES) {
            throw new BusinessException(ErrorCode.DESIGN_SOURCE_FILE_LIMIT_REACHED,
                    "A design holds at most " + MAX_SOURCE_FILES + " source files")
                    .localized("refusal.design.sourceFileLimit", MAX_SOURCE_FILES);
        }
        if (assetId != null && assets.findByDraftIdAndId(draft.getId(), assetId).isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "The design has no image " + assetId);
        }
    }

    /**
     * The caller's own design. {@code lock} takes the design's row lock, which serialises the file count with every
     * other write of the design, and reads the row as it is now.
     */
    private DesignDraftJpaEntity ownDesign(UUID designId, UUID userId, boolean lock) {
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        DesignDraftJpaEntity draft = (lock ? drafts.lockById(designId) : drafts.findById(designId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (lock) {
            entityManager.refresh(draft);
        }
        CustomerDesignRules.requireOwner(userId, draft.getOwnerUserId(), draft.getStatus());
        if (draft.getTemplateId() == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "This design was not started on a template");
        }
        return draft;
    }

    private void readable(UUID designId, UUID userId, DesignReadRights rights) {
        DesignDraftJpaEntity draft = drafts.findById(designId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        CustomerDesignRules.requireReader(userId, draft.getOwnerUserId(), draft.getCustomerId(), draft.getStatus(),
                draft.getTemplateId() != null, rights, () -> drafts.hasOpenQuoteRequest(designId),
                () -> drafts.forwardedBySales(designId));
    }

    /** The same key names the same upload: same bytes, name, format and image, or the key was reused for another. */
    private static SourceFileView replayed(SourceFileView earlier, String checksum, FileUpload upload, UUID assetId) {
        if (!earlier.checksum().equals(checksum) || !earlier.originalName().equals(upload.originalName())
                || !earlier.contentType().equals(upload.contentType())
                || !java.util.Objects.equals(earlier.assetId(), assetId)) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        return earlier;
    }

    private static SourceFileView view(DesignSourceFileJpaEntity file) {
        return new SourceFileView(file.getSourceFileId(), file.getDraftId(), file.getAssetId(), file.getFormat(),
                file.getOriginalName(), file.getContentType(), file.getSizeBytes(), file.getChecksum(),
                file.getCreatedAt());
    }
}
