package com.stockflow.design.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.design.internal.domain.LibraryDrawing;
import com.stockflow.design.internal.domain.LibrarySample;
import com.stockflow.design.internal.domain.LibrarySample.Piece;
import com.stockflow.design.internal.domain.LibrarySampleRules;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.entity.DesignLibraryItemJpaEntity;
import com.stockflow.design.internal.entity.DesignLibrarySampleJpaEntity;
import com.stockflow.design.internal.repository.DesignLibraryItemJpaRepository;
import com.stockflow.design.internal.repository.DesignLibrarySampleDrawingJpaRepository;
import com.stockflow.design.internal.repository.DesignLibrarySampleDrawingJpaRepository.Frame;
import com.stockflow.design.internal.repository.DesignLibrarySampleJpaRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The design library's finished samples (kltn-docs 12 §4.13 steps 51-53, BR-30): put together in the back office, shown,
 * hidden, deleted. A sample copies what it is made of and a design copies the sample, so changing any of the three
 * leaves the others as they are.
 */
@Service
@Transactional
public class DesignLibrarySampleService {

    private final DesignLibrarySampleJpaRepository samples;
    private final DesignLibrarySampleDrawingJpaRepository drawings;
    private final DesignLibraryItemJpaRepository items;

    DesignLibrarySampleService(DesignLibrarySampleJpaRepository samples,
                               DesignLibrarySampleDrawingJpaRepository drawings,
                               DesignLibraryItemJpaRepository items) {
        this.samples = samples;
        this.drawings = drawings;
        this.items = items;
    }

    /** The list's filters; each left out is null. */
    public record Filter(String q, LibraryStatus status, LibrarySample.Layout layout, LibrarySample.Family family) {
    }

    /**
     * A sample as it is answered; its drawings are named, not drawn.
     *
     * @param lastModifiedAt when it last changed, or was added
     */
    public record SampleView(UUID id, String name, LibrarySample sample, LibraryStatus status, long version,
                             Instant lastModifiedAt) {
    }

    public record DrawingView(String key, double width, double height, List<LibraryDrawing.Shape> shapes) {
    }

    @Transactional(readOnly = true)
    public Page<SampleView> search(Filter filter, Pageable page) {
        return samples.search(filter.status(), filter.layout(), filter.family() == null ? null
                : filter.family().name(), LibraryNames.pattern(filter.q()), page).map(DesignLibrarySampleService::view);
    }

    @Transactional(readOnly = true)
    public List<SampleView> shown() {
        return samples.shown().stream().map(DesignLibrarySampleService::view).toList();
    }

    /** @throws BusinessException {@code DESIGN_LIBRARY_ITEM_NOT_FOUND} */
    @Transactional(readOnly = true)
    public SampleView get(UUID id) {
        return view(samples.findById(id).orElseThrow(DesignLibrarySampleService::notFound));
    }

    /** @throws BusinessException {@code DESIGN_LIBRARY_ITEM_NOT_FOUND} when no sample ever kept it */
    @Transactional(readOnly = true)
    public DrawingView drawing(String key) {
        return drawings.findById(key).map(drawing -> new DrawingView(drawing.getKey(), drawing.getWidth(),
                drawing.getHeight(), drawing.getShapes())).orElseThrow(DesignLibrarySampleService::notFound);
    }

    /**
     * A new, hidden sample.
     *
     * @param itemIds the library item each piece copies, null where the piece says itself what it is
     * @throws BusinessException {@code VALIDATION_FAILED}, {@code DESIGN_LIBRARY_NAME_TAKEN}
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-library-sample", resourceId = "#result?.id()")
    public SampleView create(String name, LibrarySample sent, List<UUID> itemIds) {
        String wanted = free(name, LibraryNames.NOBODY);
        return save(new DesignLibrarySampleJpaEntity(Identifiers.newId(), wanted, checked(sent, itemIds)));
    }

    /**
     * @throws BusinessException {@code DESIGN_LIBRARY_ITEM_NOT_FOUND}, {@code OPTIMISTIC_LOCK}, and what
     *         {@link #create} refuses
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design-library-sample", resourceId = "#id")
    public SampleView update(UUID id, long version, String name, LibrarySample sent, List<UUID> itemIds) {
        DesignLibrarySampleJpaEntity sample = locked(id, version);
        String wanted = free(name, id);
        sample.update(wanted, checked(sent, itemIds));
        return save(sample);
    }

    @Auditable(action = AuditAction.UPDATE, resourceType = "design-library-sample", resourceId = "#id")
    public SampleView switchTo(UUID id, long version, LibraryStatus target) {
        DesignLibrarySampleJpaEntity sample = locked(id, version);
        sample.setStatus(target);
        return save(sample);
    }

    @Auditable(action = AuditAction.DELETE, resourceType = "design-library-sample", resourceId = "#id")
    public void delete(UUID id, long version) {
        samples.delete(locked(id, version));
    }

    private LibrarySample checked(LibrarySample sent, List<UUID> itemIds) {
        List<Piece> named = new ArrayList<>();
        for (int i = 0; i < sent.pieces().size(); i++) {
            named.add(copied(sent.pieces().get(i), itemIds.get(i)));
        }
        Map<String, Frame> frames = drawings.frames(named.stream().map(Piece::drawingKey).filter(Objects::nonNull)
                .distinct().toList()).stream().collect(Collectors.toMap(Frame::getKey, Function.identity()));
        List<Piece> framed = named.stream().map(piece -> {
            Frame frame = frames.get(piece.drawingKey());
            return frame == null ? piece : new Piece(piece.role(), piece.name(), piece.inks(), piece.drawingKey(),
                    frame.getWidth(), frame.getHeight(), piece.room(), piece.text());
        }).toList();
        var checked = LibrarySampleRules.check(new LibrarySample(sent.layout(), sent.placements(), sent.colours(),
                sent.face(), sent.nameInk(), sent.lineInk(), sent.labelStyle(), sent.labelFill(), sent.labelLine(),
                sent.spaced(), sent.saySmall(), framed), frames.values().stream()
                .collect(Collectors.toMap(Frame::getKey, Frame::getColourCount)));
        if (checked.sample() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Not a sample: " + checked.problems(),
                    checked.problems().stream().map(problem -> FieldError.localized(problem.field(), problem.key(),
                            problem.key(), "refusal.designLibrary." + problem.key(), problem.args().toArray()))
                            .toList());
        }
        return checked.sample();
    }

    /** The piece with the item's drawing in it, kept for samples from now on; without one when the item is gone. */
    private Piece copied(Piece piece, UUID itemId) {
        if (itemId == null) {
            return piece;
        }
        DesignLibraryItemJpaEntity item = piece.drawingKey() == null ? items.findById(itemId).orElse(null) : null;
        if (item != null) {
            drawings.keepDrawingOf(itemId);
        }
        String name = piece.name() == null && item != null ? item.getName() : piece.name();
        return new Piece(piece.role(), name, piece.inks(), item == null ? null : item.getDrawingKey(), null, null,
                piece.room(), piece.text());
    }

    private String free(String name, UUID excluding) {
        String wanted = LibraryNames.require(name, DesignLibraryItemService.MAX_NAME);
        if (samples.nameTaken(wanted, excluding)) {
            throw LibraryNames.taken(wanted);
        }
        return wanted;
    }

    private DesignLibrarySampleJpaEntity locked(UUID id, long version) {
        DesignLibrarySampleJpaEntity sample = samples.lockById(id)
                .orElseThrow(DesignLibrarySampleService::notFound);
        LibraryNames.requireVersion(sample.getVersion(), version);
        return sample;
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.DESIGN_LIBRARY_ITEM_NOT_FOUND);
    }

    private SampleView save(DesignLibrarySampleJpaEntity sample) {
        return view(LibraryNames.unique("uk_design_library_sample_name", sample.getName(),
                () -> samples.saveAndFlush(sample)));
    }

    private static SampleView view(DesignLibrarySampleJpaEntity sample) {
        return new SampleView(sample.getId(), sample.getName(), sample.getSample(), sample.getStatus(),
                sample.getVersion(),
                sample.getLastModifiedAt() == null ? sample.getCreatedAt() : sample.getLastModifiedAt());
    }
}
