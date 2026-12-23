package com.stockflow.design.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.storage.ContentTypePolicy;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.StorageException;
import com.stockflow.design.internal.domain.DrawingProblem;
import com.stockflow.design.internal.domain.LibraryDrawing;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.domain.SvgDrawingReader;
import com.stockflow.design.internal.entity.DesignLibraryGroupJpaEntity;
import com.stockflow.design.internal.entity.DesignLibraryItemJpaEntity;
import com.stockflow.design.internal.repository.DesignLibraryGroupJpaRepository;
import com.stockflow.design.internal.repository.DesignLibraryItemJpaRepository;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The design library's items (kltn-docs 12 §4.13, BR-27): added from an SVG file, renamed, shown and hidden, given
 * another file, deleted. An item is the original and a design holds a copy, so none of this looks at any design.
 *
 * <p>A file is read ({@link SvgDrawingReader}), scanned and stored with no transaction open; a short transaction then
 * writes the row and keeps the file, or fails and the file is taken back ({@link PreparedFiles}). The file an item no
 * longer names is deleted after the commit that stopped naming it; if that fails the orphaned-file sweep takes it.</p>
 */
@Service
@Transactional
public class DesignLibraryItemService {

    static final int MAX_NAME = 100;
    private static final String SVG = "image/svg+xml";
    private static final byte[] SIGNATURE = "<svg xmlns=\"http://www.w3.org/2000/svg\">"
            .getBytes(StandardCharsets.UTF_8);
    private static final Logger log = LoggerFactory.getLogger(DesignLibraryItemService.class);

    private final DesignLibraryItemJpaRepository items;
    private final DesignLibraryGroupJpaRepository groups;
    private final FileTransfers files;
    private final FileStorage storage;
    private final TransactionOperations tx;

    DesignLibraryItemService(DesignLibraryItemJpaRepository items, DesignLibraryGroupJpaRepository groups,
                             FileTransfers files, FileStorage storage, TransactionOperations tx) {
        this.items = items;
        this.groups = groups;
        this.files = files;
        this.storage = storage;
        this.tx = tx;
    }

    /** The list's filters; each left out is null. */
    public record Filter(LibraryKind kind, String q, UUID groupId, LibraryStatus status, Integer colourCount) {
    }

    /**
     * An item as it is answered. {@code colours[i]} is what slot {@code i} of {@code shapes} was drawn in; the frame's
     * longer side is 1000.
     *
     * @param key            what a design names the copy it keeps of this drawing by
     * @param lastModifiedAt when it last changed, or was added
     */
    public record ItemView(UUID id, LibraryKind kind, UUID groupId, String groupName, int groupSortOrder, String name,
                           String key, int colourCount, List<String> colours, double width, double height,
                           List<LibraryDrawing.Shape> shapes, LibraryStatus status, int sortOrder, String sourceName,
                           long sourceSize, long version, Instant lastModifiedAt) {
    }

    /** What an upload would become, without keeping anything. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public SvgDrawingReader.Reading read(LibraryKind kind, FileUpload upload) {
        return SvgDrawingReader.read(bytes(upload), kind);
    }

    @Transactional(readOnly = true)
    public Page<ItemView> search(Filter filter, Pageable page) {
        return items.search(filter.kind(), filter.groupId(), filter.status(), filter.colourCount(),
                pattern(filter.q()), page).map(DesignLibraryItemService::view);
    }

    /** The shown items of a kind, in the studio's order, each with its group. */
    @Transactional(readOnly = true)
    public List<ItemView> shown(LibraryKind kind) {
        return items.shown(kind).stream().map(DesignLibraryItemService::view).toList();
    }

    /**
     * A new, hidden item.
     *
     * @throws BusinessException {@code VALIDATION_FAILED}, {@code DESIGN_LIBRARY_GROUP_NOT_FOUND},
     *         {@code DESIGN_LIBRARY_NAME_TAKEN}, {@code DESIGN_LIBRARY_DRAWING_REFUSED}, and an upload's own refusals
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-library-item", resourceId = "#result?.id()")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ItemView create(LibraryKind kind, String name, UUID groupId, Integer sortOrder,
                                             FileUpload upload) {
        String wanted = LibraryNames.require(name, MAX_NAME);
        tx.executeWithoutResult(status -> {
            group(groupId, kind);
            requireFree(kind, wanted, LibraryNames.NOBODY);
        });
        return stored(kind, upload, file -> {
            requireFree(kind, wanted, LibraryNames.NOBODY);
            var item = new DesignLibraryItemJpaEntity(Identifiers.newId(), kind, group(groupId, kind), wanted,
                    sortOrder == null ? 0 : sortOrder);
            file.draw(item);
            return save(item);
        });
    }

    /**
     * @throws BusinessException {@code DESIGN_LIBRARY_ITEM_NOT_FOUND}, {@code OPTIMISTIC_LOCK},
     *         {@code VALIDATION_FAILED}, {@code DESIGN_LIBRARY_GROUP_NOT_FOUND}, {@code DESIGN_LIBRARY_NAME_TAKEN}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design-library-item", resourceId = "#id")
    public ItemView update(UUID id, long version, String name, UUID groupId, Integer sortOrder) {
        DesignLibraryItemJpaEntity item = locked(id, version);
        String wanted = LibraryNames.require(name, MAX_NAME);
        requireFree(item.getKind(), wanted, id);
        item.update(group(groupId, item.getKind()), wanted, sortOrder == null ? item.getSortOrder() : sortOrder);
        return save(item);
    }

    /**
     * Another file for the item: its drawing, colours and key change with it, designs that used the old one do not.
     *
     * @throws BusinessException {@code DESIGN_LIBRARY_ITEM_NOT_FOUND}, {@code OPTIMISTIC_LOCK},
     *         {@code DESIGN_LIBRARY_DRAWING_REFUSED}, and an upload's own refusals
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design-library-item", resourceId = "#id")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ItemView redraw(UUID id, long version, FileUpload upload) {
        // Read first without a lock: a stale version is refused before anything is scanned or stored.
        LibraryKind kind = tx.execute(status -> {
            DesignLibraryItemJpaEntity item = found(id);
            LibraryNames.requireVersion(item.getVersion(), version);
            return item.getKind();
        });
        return stored(kind, upload, file -> {
            DesignLibraryItemJpaEntity item = locked(id, version);
            String replaced = item.getSourceKey();
            file.draw(item);
            ItemView saved = save(item);
            deleteAfterCommit(replaced);
            return saved;
        });
    }

    @Auditable(action = AuditAction.UPDATE, resourceType = "design-library-item", resourceId = "#id")
    public ItemView switchTo(UUID id, long version, LibraryStatus target) {
        DesignLibraryItemJpaEntity item = locked(id, version);
        item.setStatus(target);
        return save(item);
    }

    @Auditable(action = AuditAction.DELETE, resourceType = "design-library-item", resourceId = "#id")
    public void delete(UUID id, long version) {
        DesignLibraryItemJpaEntity item = locked(id, version);
        items.delete(item);
        items.flush();
        deleteAfterCommit(item.getSourceKey());
    }

    /** A link that saves the original SVG as an attachment; it is never shown in a page. */
    @Transactional(readOnly = true)
    public DownloadLink source(UUID id) {
        DesignLibraryItemJpaEntity item = found(id);
        return files.downloadLink(item.getSourceKey(), item.getSourceName());
    }

    /** A drawing and the stored file it was read from. */
    private record DrawnFile(LibraryDrawing drawing, PreparedFiles.PreparedFile file) {

        void draw(DesignLibraryItemJpaEntity item) {
            item.draw(drawing, file.file().key(), file.file().originalName(), file.file().sizeBytes(), file.sha256());
        }
    }

    /** Reads, scans and stores the upload, then runs {@code write} in a transaction that keeps the file on commit. */
    private ItemView stored(LibraryKind kind, FileUpload upload, Function<DrawnFile, ItemView> write) {
        byte[] svg = bytes(upload);
        SvgDrawingReader.Reading reading = SvgDrawingReader.read(svg, kind);
        if (reading.drawing() == null) {
            throw refused(reading.problems());
        }
        var recognised = new FileUpload(upload.originalName(), SVG, svg.length, new ByteArrayInputStream(svg));
        try (PreparedFiles prepared = files.prepare(FileCategory.DESIGN_LIBRARY, recognised)) {
            return tx.execute(status -> {
                ItemView item = write.apply(new DrawnFile(reading.drawing(), prepared.single()));
                prepared.adopt();
                return item;
            });
        }
    }

    /**
     * The upload's bytes, once its size is allowed. Its type is not asked here: a file that is no SVG is answered by
     * the reader, with the other reasons a file cannot be used, and the store checks the signature again.
     */
    private static byte[] bytes(FileUpload upload) {
        ContentTypePolicy.check(FileCategory.DESIGN_LIBRARY, SVG, upload.sizeBytes(), SIGNATURE);
        try {
            return upload.content().readNBytes((int) FileCategory.DESIGN_LIBRARY.maxBytes());
        } catch (IOException ex) {
            throw new StorageException("Could not read the uploaded library file", ex);
        }
    }

    /** The bundle key of why a file cannot be used. */
    public static String messageKey(DrawingProblem problem) {
        return "refusal.designLibrary.drawing." + problem.code().name();
    }

    private static BusinessException refused(List<DrawingProblem> problems) {
        return new BusinessException(ErrorCode.DESIGN_LIBRARY_DRAWING_REFUSED, "The SVG cannot be used: " + problems,
                problems.stream().map(problem -> FieldError.localized("file", problem.code().name(),
                        problem.code().name(), messageKey(problem), problem.args().values().toArray())).toList())
                .localized("error.DESIGN_LIBRARY_DRAWING_REFUSED");
    }

    private ItemView save(DesignLibraryItemJpaEntity item) {
        return view(LibraryNames.unique("uk_design_library_item_name", item.getName(),
                () -> items.saveAndFlush(item)));
    }

    private static ItemView view(DesignLibraryItemJpaEntity item) {
        DesignLibraryGroupJpaEntity group = item.getGroup();
        return new ItemView(item.getId(), item.getKind(), group.getId(), group.getName(), group.getSortOrder(),
                item.getName(), item.getDrawingKey(), item.getColourCount(), item.getColours(), item.getWidth(),
                item.getHeight(), item.getShapes(), item.getStatus(), item.getSortOrder(), item.getSourceName(),
                item.getSourceSize(), item.getVersion(),
                item.getLastModifiedAt() == null ? item.getCreatedAt() : item.getLastModifiedAt());
    }

    private void requireFree(LibraryKind kind, String name, UUID excluding) {
        if (items.nameTaken(kind, name, excluding)) {
            throw LibraryNames.taken(name);
        }
    }

    private DesignLibraryGroupJpaEntity group(UUID id, LibraryKind kind) {
        return (id == null ? java.util.Optional.<DesignLibraryGroupJpaEntity>empty() : groups.findById(id))
                .filter(group -> group.getKind() == kind)
                .orElseThrow(() -> new BusinessException(ErrorCode.DESIGN_LIBRARY_GROUP_NOT_FOUND,
                        "No group " + id + " for " + kind, List.of(FieldError.localized("groupId", "No such group",
                                "NotFound", "refusal.designLibrary.group"))).localized("refusal.designLibrary.group"));
    }

    private DesignLibraryItemJpaEntity found(UUID id) {
        return items.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.DESIGN_LIBRARY_ITEM_NOT_FOUND));
    }

    private DesignLibraryItemJpaEntity locked(UUID id, long version) {
        DesignLibraryItemJpaEntity item = items.lockById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.DESIGN_LIBRARY_ITEM_NOT_FOUND));
        LibraryNames.requireVersion(item.getVersion(), version);
        return item;
    }

    private void deleteAfterCommit(String key) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    storage.delete(key);
                } catch (RuntimeException left) {
                    log.warn("Library file {} is no longer used and could not be deleted; the orphaned-file sweep "
                            + "takes it", key, left);
                }
            }
        });
    }

    /** "Cà phê" → {@code %ca phe%}, folded as {@code public.unaccent} folds the stored name. */
    private static String pattern(String q) {
        if (q == null || q.isBlank()) {
            return null;
        }
        String folded = Normalizer.normalize(q.strip().toLowerCase(Locale.ROOT), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replace('đ', 'd');
        return "%" + folded.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }
}
