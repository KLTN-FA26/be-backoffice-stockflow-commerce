package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What one workshop prints for one delivery batch of a confirmed order of a contract (4A-2, kltn-docs 17 §4.3, §5.3;
 * BR-05, BR-06, BR-23, BR-24, BR-26). The Production Coordinator draws it up for what the batch lacks at the order's
 * shipping warehouse - the receiving warehouse - for a workshop of that warehouse, and sends it into printing ({@link
 * #send}): there is no approval step since 2026-11-20 (owner's decision), because what a second reader checked is
 * enforced by the data - never past what the batch lacks, the customer-approved design re-hashed at send, a signed
 * contract behind it, no money on it. {@code submittedAt}, {@code approvedBy}, {@code approvedAt}, {@code
 * returnedReason} and {@link ProductionOrderStatus#PENDING_APPROVAL} are kept for the orders of before, and read as
 * they were written. It is cancelled before mass printing, and closed - short, or before anything came - after it
 * started. Goods are received against it while it is {@link #receivable} (4A-5, kltn-docs 03 BR-01, BR-15), and each
 * confirmed receipt moves it on ({@link #receive}). The coordinator records the acceptance with its expected
 * completion day, and the start of mass printing when no print sample is to be approved; with one, the customer's
 * approval of a sample round starts it ({@link SampleRounds}, 4A-4).
 *
 * <p>A {@link ProductionOrderKind#REPLACEMENT} ({@link #drawUpReplacement}, 17 §4.13, BR-31) makes up cartons of
 * another production order of the same sales order written off as damaged after they were received: it names them
 * ({@link Replacement}) and makes no more cartons of a SKU than they wrote off ({@link #maxCartons}). Otherwise it lives
 * as any other - edited, sent, received, cancelled, closed.</p>
 *
 * <p>Every change of status is kept with who, when and why ({@link #pullChanges}). The database holds the same rules
 * ({@code ordering.check_production_order}, the CHECKs of {@code production_order}, and for a replacement
 * {@code check_production_order_write_off} and {@code check_replacement_cartons}).</p>
 */
public final class ProductionOrder {

    /** The longest reason or note kept. */
    public static final int TEXT_MAX = 500;

    /** Accepted and still making goods: when they are expected done means something. */
    private static final java.util.Set<ProductionOrderStatus> EXPECTING = java.util.EnumSet.of(
            ProductionOrderStatus.ACCEPTED, ProductionOrderStatus.SAMPLE_PENDING, ProductionOrderStatus.IN_PRODUCTION,
            ProductionOrderStatus.PARTIALLY_RECEIVED);

    /**
     * One line: the order line's SKU, in whole cartons of its standard count, and the approved design it is printed to
     * with the checksum of its print files (BR-05).
     *
     * @param plateSetId the plate set it prints with ({@code PlateSetService.assign}): chosen for its workshop when
     *                   drawn up, chosen again when the workshop changes or new plates are made, fixed once in
     *                   production
     */
    public record Line(UUID id, UUID orderLineId, String sku, int cartons, int unitsPerCarton, UUID designSnapshotId,
                       String printFileChecksum, String packingRequirements, int receivedCartons, UUID plateSetId) {

        public Line {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(plateSetId, "plateSetId");
            Objects.requireNonNull(orderLineId, "orderLineId");
            Objects.requireNonNull(sku, "sku");
            Objects.requireNonNull(designSnapshotId, "designSnapshotId");
            Objects.requireNonNull(printFileChecksum, "printFileChecksum");
            if (cartons < 1 || unitsPerCarton < 1) {
                throw new IllegalArgumentException("A line makes whole cartons of a standard count");
            }
            if (receivedCartons < 0 || receivedCartons > cartons) {
                throw new IllegalArgumentException("Received cartons are between none and all of them");
            }
        }

        public int totalUnits() {
            return cartons * unitsPerCarton;
        }

        Line withCartons(int newCartons, String packing) {
            return new Line(id, orderLineId, sku, newCartons, unitsPerCarton, designSnapshotId, printFileChecksum,
                    packing, receivedCartons, plateSetId);
        }

        /** The same line printing with set {@code setId}. */
        Line withPlateSet(UUID setId) {
            return new Line(id, orderLineId, sku, cartons, unitsPerCarton, designSnapshotId, printFileChecksum,
                    packingRequirements, receivedCartons, setId);
        }

        /** The same line with {@code more} cartons received. */
        Line receiving(int more) {
            return new Line(id, orderLineId, sku, cartons, unitsPerCarton, designSnapshotId, printFileChecksum,
                    packingRequirements, receivedCartons + more, plateSetId);
        }

        /** Every carton it orders has been received. */
        public boolean fullyReceived() {
            return receivedCartons == cartons;
        }
    }

    /** A change of status, to be kept. */
    public record Change(ProductionOrderStatus from, ProductionOrderStatus to, String reason, UUID by, Instant at) {
    }

    /**
     * What the coordinator may change while it is a draft (B33: the need-by date too).
     *
     * @param by         who edits it: who enters new plates made at the workshop ({@link PlateAction#NEW_AT_PRODUCER})
     * @param workshopId the workshop to print it instead, of the same warehouse; null keeps the one it has. The caller
     *                   has checked that it is active and prints every line
     */
    public record Draft(LocalDate needByDate, String note,
                        boolean sampleApprovalRequired, String sampleWaiverReason,
                        Map<UUID, LineEdit> lines, UUID by, UUID workshopId) {

        /** An edit that keeps the workshop. */
        public Draft(LocalDate needByDate, String note, boolean sampleApprovalRequired,
                     String sampleWaiverReason, Map<UUID, LineEdit> lines, UUID by) {
            this(needByDate, note, sampleApprovalRequired, sampleWaiverReason, lines, by, null);
        }

        /** An edit that makes no new plates. */
        public Draft(LocalDate needByDate, String note, boolean sampleApprovalRequired,
                     String sampleWaiverReason, Map<UUID, LineEdit> lines) {
            this(needByDate, note, sampleApprovalRequired, sampleWaiverReason, lines, null);
        }
    }

    /**
     * A line's new cartons and packing requirements, by order line, and what to do when its plate set is kept by
     * another workshop (THIET-KE c.12): TRANSFER it (the default) or make new plates at this workshop for
     * {@code plateCost}.
     */
    public record LineEdit(int cartons, String packingRequirements, PlateAction plateAction, BigDecimal plateCost) {

        public LineEdit(int cartons, String packingRequirements) {
            this(cartons, packingRequirements, null, null);
        }
    }

    /** What a line does with plates kept by another workshop. */
    public enum PlateAction { TRANSFER, NEW_AT_PRODUCER }

    /** A posted {@code DAMAGED} write-off of one whole carton of {@code sku}, made up by a replacement (17 BR-31). */
    public record WriteOff(UUID adjustmentId, String sku) {

        public WriteOff {
            Objects.requireNonNull(adjustmentId, "adjustmentId");
            Objects.requireNonNull(sku, "sku");
        }
    }

    /**
     * What a {@link ProductionOrderKind#REPLACEMENT} makes up (17 §4.13 step 52): the production order whose cartons
     * were written off as damaged, and those write-offs - one carton each, at least one.
     */
    /** A live replacement production order as its original lists it (17 §4.13, #526). */
    public record ReplacementRef(UUID id, String code, String status) {
    }

    public record Replacement(UUID replacesId, List<WriteOff> writeOffs) {

        public Replacement {
            Objects.requireNonNull(replacesId, "replacesId");
            writeOffs = List.copyOf(writeOffs);
            if (writeOffs.isEmpty()) {
                throw invalid("A replacement production order names the write-offs it makes up (BR-31)");
            }
            if (writeOffs.stream().map(WriteOff::adjustmentId).distinct().count() != writeOffs.size()) {
                throw invalid("A write-off is made up once");
            }
        }

        /** The cartons of {@code sku} written off: one per write-off. */
        public int cartonsOf(String sku) {
            return (int) writeOffs.stream().filter(writeOff -> writeOff.sku().equals(sku)).count();
        }
    }

    private final UUID id;
    private final String code;
    private final UUID salesOrderId;
    private final UUID deliveryBatchId;
    private final UUID customerId;
    private UUID receivingWarehouseId;
    private UUID workshopId;
    private String workshopName;
    private LocalDate needByDate;
    private ProductionOrderStatus status;
    private boolean sampleApprovalRequired;
    private final boolean sampleRequiredByDefault;
    private String sampleWaiverReason;
    private String note;
    private final UUID drawnUpBy;
    private Instant submittedAt;
    private UUID approvedBy;
    private Instant approvedAt;
    private String returnedReason;
    private Instant sentAt;
    private UUID sentBy;
    private Instant productionStartedAt;
    private LocalDate expectedCompletionDate;
    private String acceptanceNote;
    private UUID cancelledBy;
    private Instant cancelledAt;
    private String cancellationReason;
    private UUID closedBy;
    private Instant closedAt;
    private String closingReason;
    private List<Line> lines;
    private final Replacement replacement;
    /** P7c: the shortfall card a {@link ProductionOrderKind#MAKE_UP} makes the missing cartons of; null otherwise. */
    private UUID makeUpCardId;
    private String lostCartonsNote;
    private Instant lostCartonsConfirmedAt;
    private final long version;
    private final List<Change> changes = new ArrayList<>();
    /**
     * The lines whose set {@link #assignPlates} chose since this was read: only those are written with their set
     * (SOAT-CODE-2 #2). Every other line keeps the set stored, which a remake or a retirement may have moved since
     * this was read - writing back the set read would undo the move, or be refused for a set retired meanwhile.
     */
    private final Set<UUID> platesChosen = new LinkedHashSet<>();

    /** Restores one as stored before an expected completion day was given (or it was never accepted). */
    public ProductionOrder(UUID id, String code, UUID salesOrderId, UUID deliveryBatchId, UUID customerId,
                           UUID receivingWarehouseId, UUID workshopId, String workshopName, LocalDate needByDate,
                           ProductionOrderStatus status, boolean sampleApprovalRequired,
                           boolean sampleRequiredByDefault, String sampleWaiverReason, String note,
                           UUID drawnUpBy, Instant submittedAt, UUID approvedBy,
                           Instant approvedAt, String returnedReason, Instant sentAt, UUID sentBy,
                           Instant productionStartedAt, UUID cancelledBy, Instant cancelledAt,
                           String cancellationReason, UUID closedBy, Instant closedAt, String closingReason,
                           List<Line> lines, long version) {
        this(id, code, salesOrderId, deliveryBatchId, customerId, receivingWarehouseId, workshopId, workshopName,
                needByDate, status,
                sampleApprovalRequired, sampleRequiredByDefault, sampleWaiverReason, note,
                drawnUpBy, submittedAt, approvedBy, approvedAt, returnedReason, sentAt, sentBy, productionStartedAt,
                null, null,
                cancelledBy, cancelledAt, cancellationReason, closedBy, closedAt, closingReason, lines, version);
    }

    /** Restores a {@link ProductionOrderKind#STANDARD} one as stored. */
    public ProductionOrder(UUID id, String code, UUID salesOrderId, UUID deliveryBatchId, UUID customerId,
                           UUID receivingWarehouseId, UUID workshopId, String workshopName, LocalDate needByDate,
                           ProductionOrderStatus status, boolean sampleApprovalRequired,
                           boolean sampleRequiredByDefault, String sampleWaiverReason, String note,
                           UUID drawnUpBy, Instant submittedAt, UUID approvedBy,
                           Instant approvedAt, String returnedReason, Instant sentAt, UUID sentBy,
                           Instant productionStartedAt, LocalDate expectedCompletionDate, String acceptanceNote,
                           UUID cancelledBy, Instant cancelledAt, String cancellationReason, UUID closedBy, Instant closedAt,
                           String closingReason,
                           List<Line> lines, long version) {
        this(id, code, salesOrderId, deliveryBatchId, customerId, receivingWarehouseId, workshopId, workshopName,
                needByDate, status,
                sampleApprovalRequired, sampleRequiredByDefault, sampleWaiverReason, note, drawnUpBy, submittedAt,
                approvedBy, approvedAt, returnedReason, sentAt, sentBy, productionStartedAt, expectedCompletionDate,
                acceptanceNote, cancelledBy, cancelledAt, cancellationReason, closedBy, closedAt, closingReason, lines,
                null, version);
    }

    /** Restores one as stored; {@code replacement} is null for a {@link ProductionOrderKind#STANDARD} one. */
    public ProductionOrder(UUID id, String code, UUID salesOrderId, UUID deliveryBatchId, UUID customerId,
                           UUID receivingWarehouseId, UUID workshopId, String workshopName, LocalDate needByDate,
                           ProductionOrderStatus status, boolean sampleApprovalRequired,
                           boolean sampleRequiredByDefault, String sampleWaiverReason, String note,
                           UUID drawnUpBy, Instant submittedAt, UUID approvedBy,
                           Instant approvedAt, String returnedReason, Instant sentAt, UUID sentBy,
                           Instant productionStartedAt, LocalDate expectedCompletionDate, String acceptanceNote,
                           UUID cancelledBy, Instant cancelledAt, String cancellationReason, UUID closedBy, Instant closedAt,
                           String closingReason,
                           List<Line> lines, Replacement replacement, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.code = Objects.requireNonNull(code, "code");
        this.salesOrderId = Objects.requireNonNull(salesOrderId, "salesOrderId");
        this.deliveryBatchId = Objects.requireNonNull(deliveryBatchId, "deliveryBatchId");
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.receivingWarehouseId = Objects.requireNonNull(receivingWarehouseId, "receivingWarehouseId");
        this.workshopId = Objects.requireNonNull(workshopId, "workshopId");
        this.workshopName = workshopName;
        this.needByDate = Objects.requireNonNull(needByDate, "needByDate");
        this.status = Objects.requireNonNull(status, "status");
        this.sampleApprovalRequired = sampleApprovalRequired;
        this.sampleRequiredByDefault = sampleRequiredByDefault;
        this.sampleWaiverReason = sampleWaiverReason;
        this.note = note;
        this.drawnUpBy = Objects.requireNonNull(drawnUpBy, "drawnUpBy");
        this.submittedAt = submittedAt;
        this.approvedBy = approvedBy;
        this.approvedAt = approvedAt;
        this.returnedReason = returnedReason;
        this.sentAt = sentAt;
        this.sentBy = sentBy;
        this.productionStartedAt = productionStartedAt;
        this.expectedCompletionDate = expectedCompletionDate;
        this.acceptanceNote = acceptanceNote;
        this.cancelledBy = cancelledBy;
        this.cancelledAt = cancelledAt;
        this.cancellationReason = cancellationReason;
        this.closedBy = closedBy;
        this.closedAt = closedAt;
        this.closingReason = closingReason;
        this.lines = new ArrayList<>(lines);
        this.replacement = replacement;
        if (replacement != null && replacement.replacesId().equals(id)) {
            throw new IllegalArgumentException("A production order does not replace itself");
        }
        this.version = version;
    }

    /**
     * A DRAFT for what a delivery batch lacks (17 §4.3 step 6): the need-by date is the caller's, by default
     * {@link #needByFor} the batch's window (BR-26); a sample is required by default when one of its SKUs was never
     * produced before (BR-24).
     *
     * @throws BusinessException {@code VALIDATION_FAILED} with no line
     */
    public static ProductionOrder drawUp(String code, UUID salesOrderId, UUID deliveryBatchId, UUID customerId,
                                         UUID receivingWarehouseId, UUID workshopId,
                                         LocalDate needByDate, boolean sampleRequiredByDefault, List<Line> lines,
                                         UUID by, Instant at) {
        if (lines == null || lines.isEmpty()) {
            throw invalid("A production order makes at least one line");
        }
        ProductionOrder order = new ProductionOrder(Identifiers.newId(), code, salesOrderId, deliveryBatchId,
                customerId, receivingWarehouseId, workshopId, null, needByDate, ProductionOrderStatus.DRAFT,
                sampleRequiredByDefault, sampleRequiredByDefault, null, null, by, null, null, null,
                null, null, null, null, null, null, null, null, null, null, lines, 0L);
        order.changes.add(new Change(null, ProductionOrderStatus.DRAFT, null, Objects.requireNonNull(by, "by"), at));
        return order;
    }

    /**
     * A DRAFT {@link ProductionOrderKind#REPLACEMENT} (17 §4.13 step 52, BR-31): for the cartons of a production order
     * of the same sales order written off as damaged after they were received. Like any other it is for one delivery
     * batch - the earliest still short - and never more than the batch lacks, which the caller worked out; it makes no
     * more cartons of a SKU than {@code replacement} wrote off of it. Its print sample is not required by default: the
     * SKU has been produced (step 52), and the coordinator may still ask for one.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} with no line, or a line of a SKU none of the write-offs is
     *         of; {@code PRODUCTION_ORDER_EXCEEDS_WRITE_OFFS} beyond the cartons written off
     */
    public static ProductionOrder drawUpReplacement(String code, UUID salesOrderId, UUID deliveryBatchId,
                                                    UUID customerId, UUID receivingWarehouseId,
                                                    UUID workshopId, LocalDate needByDate, List<Line> lines, Replacement replacement,
                                                    UUID by, Instant at) {
        if (lines == null || lines.isEmpty()) {
            throw invalid("A production order makes at least one line");
        }
        Objects.requireNonNull(replacement, "replacement");
        ProductionOrder order = new ProductionOrder(Identifiers.newId(), code, salesOrderId, deliveryBatchId,
                customerId, receivingWarehouseId, workshopId, null, needByDate, ProductionOrderStatus.DRAFT, false, false,
                null, null, by, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, lines, replacement, 0L);
        order.requireWrittenOff(order.lines);
        order.changes.add(new Change(null, ProductionOrderStatus.DRAFT,
                "Replaces damaged cartons (17 BR-31)", Objects.requireNonNull(by, "by"), at));
        return order;
    }

    /**
     * The most cartons each of its order lines may make (BR-05, BR-31): what the batch lacks, {@code lacking}; for a
     * replacement, never more than the cartons of the line's SKU it makes up. A line it does not name may make none.
     */
    public Map<UUID, Integer> maxCartons(Map<UUID, Integer> lacking) {
        if (replacement == null) {
            return lacking;
        }
        Map<UUID, Integer> max = new java.util.HashMap<>();
        lines.forEach(line -> max.put(line.orderLineId(), Math.min(lacking.getOrDefault(line.orderLineId(), 0),
                replacement.cartonsOf(line.sku()))));
        return max;
    }

    /** A replacement's lines make no more cartons of a SKU than its write-offs wrote off of it (BR-31). */
    private void requireWrittenOff(List<Line> made) {
        if (replacement == null) {
            return;
        }
        List<String> over = new ArrayList<>();
        for (Line line : made) {
            int writtenOff = replacement.cartonsOf(line.sku());
            if (writtenOff == 0) {
                throw invalid("%s: none of the write-offs replaced is of this SKU (BR-31)".formatted(line.sku()));
            }
            if (line.cartons() > writtenOff) {
                over.add("%s: %d carton(s) written off, not %d".formatted(line.sku(), writtenOff, line.cartons()));
            }
        }
        if (!over.isEmpty()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_EXCEEDS_WRITE_OFFS, ("A replacement production "
                    + "order makes no more cartons than were written off (BR-31): %s").formatted(String.join("; ",
                    over)));
        }
    }

    /**
     * The coordinator's changes to a draft (B33): need-by date, note, the sample flag - turned off when
     * it is on by default, with a reason (BR-24) - and the lines' cartons and packing requirements. {@code maxCartons}
     * says, per order line, how many cartons the line may make at most (what the batch lacks); a line it does not name
     * may make none - a slip in building the map refuses an edit rather than lifting the cap.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID} when not a draft;
     *         {@code PRODUCTION_ORDER_EXCEEDS_SHORTAGE}; {@code VALIDATION_FAILED}
     */
    public void edit(Draft draft, Map<UUID, Integer> maxCartons) {
        requireStatus(ProductionOrderStatus.DRAFT, "edited");
        Objects.requireNonNull(draft, "draft");
        String waiver = text(draft.sampleWaiverReason());
        if (!draft.sampleApprovalRequired() && sampleRequiredByDefault && waiver == null) {
            throw invalid("A SKU is produced for the first time: say why its print sample is not approved (BR-24)");
        }
        List<Line> edited = new ArrayList<>();
        for (Line line : lines) {
            LineEdit change = draft.lines() == null ? null : draft.lines().get(line.orderLineId());
            if (change == null) {
                edited.add(line);
                continue;
            }
            if (change.cartons() < 1) {
                throw invalid("A line makes at least one carton");
            }
            Line changed = line.withCartons(change.cartons(), text(change.packingRequirements()));
            // A replacement is refused for what it makes up first, so the error names the cap it went past (BR-31).
            requireWrittenOff(List.of(changed));
            requireWithin(line.sku(), change.cartons(), maxCartons.getOrDefault(line.orderLineId(), 0));
            edited.add(changed);
        }
        if (draft.lines() != null && draft.lines().keySet().stream()
                .anyMatch(key -> lines.stream().noneMatch(line -> line.orderLineId().equals(key)))) {
            throw invalid("Only the production order's own lines are edited");
        }
        this.needByDate = Objects.requireNonNull(draft.needByDate(), "needByDate");
        if (draft.workshopId() != null) {
            this.workshopId = draft.workshopId();
        }
        this.note = text(draft.note());
        this.sampleApprovalRequired = draft.sampleApprovalRequired();
        this.sampleWaiverReason = draft.sampleApprovalRequired() ? null : waiver;
        this.lines = edited;
    }

    /**
     * The plate set each line prints with, by line id (THIET-KE c.12): only while the order is not yet in production;
     * a line it does not name keeps its set.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID} once in production
     */
    public void assignPlates(Map<UUID, UUID> setByLine) {
        if (productionStartedAt != null || status == ProductionOrderStatus.CANCELLED
                || status == ProductionOrderStatus.CLOSED) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID, ("Production order %s prints with "
                    + "the plates it went into production with").formatted(code));
        }
        this.lines = lines.stream().map(line -> setByLine.containsKey(line.id())
                ? line.withPlateSet(setByLine.get(line.id())) : line).toList();
        lines.stream().map(Line::id).filter(setByLine::containsKey).forEach(platesChosen::add);
    }

    /** The lines whose set was chosen since this was read ({@link #assignPlates}); the repository writes only theirs. */
    public Set<UUID> platesChosen() {
        return Collections.unmodifiableSet(platesChosen);
    }

    /**
     * 4B-8 (kltn-docs 17 §4.5 "Dời cửa sổ giao", BR-26): the window of its delivery batch moved, so a draft takes the
     * default needed-by date again - {@link #needByFor} of the window in force, which the caller works out. One already
     * sent keeps its date: the production coordinator changes it if it must.
     *
     * @return whether the date changed
     */
    public boolean followWindow(LocalDate needBy) {
        if (status != ProductionOrderStatus.DRAFT || needBy == null || needBy.equals(needByDate)) {
            return false;
        }
        this.needByDate = needBy;
        return true;
    }

    /**
     * The default needed-by date of a production order for a batch whose window starts on {@code windowStart} (BR-26;
     * plan 2 of 2026-12-04, section B): {@code leadDays} before it, for the warehouse to receive, pick and load the goods
     * before the batch is due - a batch agreed as "deliver by X" starts on X - and never before {@code today}.
     */
    public static LocalDate needByFor(LocalDate windowStart, int leadDays, LocalDate today) {
        LocalDate needBy = Objects.requireNonNull(windowStart, "windowStart").minusDays(leadDays);
        return needBy.isBefore(today) ? today : needBy;
    }

    /**
     * Every line makes no more cartons than {@code maxCartons} allows for its order line (what the batch lacks, BR-05);
     * a line it does not name may make none.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_EXCEEDS_SHORTAGE}
     */
    public void requireWithin(Map<UUID, Integer> maxCartons) {
        lines.forEach(line -> requireWithin(line.sku(), line.cartons(),
                maxCartons.getOrDefault(line.orderLineId(), 0)));
    }

    /** @throws BusinessException {@code PRODUCTION_ORDER_EXCEEDS_SHORTAGE} for more than {@code max} cartons */
    public static void requireWithin(String sku, int cartons, int max) {
        if (cartons > max) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_EXCEEDS_SHORTAGE, ("%s: the batch lacks %d "
                    + "carton(s), not %d").formatted(sku, max, cartons));
        }
    }

    /**
     * Sent into printing by the coordinator (17 §4.3 step 7, BR-23 as rewritten on 2026-11-20): DRAFT → SENT, with
     * who sent it and when, both written once (the database refuses a change). The one who drew it up may send it:
     * there is no second person to check what the data already holds. From then on its workshop is fixed.
     *
     * @param workshopName the workshop's name today, kept as written: a rename later does not reword what was sent
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID} unless a draft
     */
    public void send(String workshopName, UUID by, Instant at) {
        Objects.requireNonNull(workshopName, "workshopName");
        move(ProductionOrderStatus.SENT, null, by, at, "sent");
        this.workshopName = workshopName;
        this.sentBy = by;
        this.sentAt = at;
    }

    /**
     * Cancelled before mass printing, with a reason (BR-06): from DRAFT, SENT, ACCEPTED or SAMPLE_PENDING.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID} once mass printing started
     */
    public void cancel(String reason, UUID by, Instant at) {
        String why = required(reason, "Cancelling a production order says why (BR-06)");
        move(ProductionOrderStatus.CANCELLED, why, by, at, "cancelled");
        this.cancelledBy = by;
        this.cancelledAt = at;
        this.cancellationReason = why;
    }

    /**
     * Closed with a reason (BR-06, 17 §4.3 step 12): IN_PRODUCTION when the printing stopped before delivering anything,
     * PARTIALLY_RECEIVED when it will not deliver the rest.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID} from any other status
     */
    public void close(String reason, UUID by, Instant at) {
        String why = required(reason, "Closing a production order says why (BR-06)");
        move(ProductionOrderStatus.CLOSED, why, by, at, "closed");
        this.closedBy = by;
        this.closedAt = at;
        this.closingReason = why;
    }

    /**
     * The printing was accepted, with when the goods will be done (17 §4.3 step 8): SENT → ACCEPTED, recorded by hand
     * by the coordinator. The day is what the AT_RISK alert compares with the need-by date (§4.12), so an acceptance
     * without one is refused rather than recorded half. The optional note is whatever the coordinator wants kept with
     * the acceptance (who said it, and how); only this method ever writes it, and the database
     * keeps it once set.
     *
     * @param note a blank one is no note
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID} unless SENT; {@code VALIDATION_FAILED} with no
     *         day, or a note over {@value #TEXT_MAX} characters
     */
    public void accept(LocalDate expectedCompletion, String note, UUID by, Instant at) {
        LocalDate day = requiredDay(expectedCompletion);
        String kept = text(note);
        move(ProductionOrderStatus.ACCEPTED, null, by, at, "accepted");
        this.expectedCompletionDate = day;
        this.acceptanceNote = kept;
    }

    /**
     * The expected completion day (17 §4.3 step 10: "có thể cập nhật ngày hoàn thành dự kiến"),
     * while it still has goods to make - accepted and not yet received, cancelled or closed.
     *
     * @return whether the day changed
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID}; {@code VALIDATION_FAILED} with no day
     */
    public boolean expectCompletion(LocalDate expectedCompletion) {
        LocalDate day = requiredDay(expectedCompletion);
        if (!EXPECTING.contains(status)) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID, ("Production order %s is %s: its "
                    + "expected completion day is recorded once it was accepted, while goods are still to "
                    + "come").formatted(code, status));
        }
        boolean changed = !day.equals(expectedCompletionDate);
        this.expectedCompletionDate = day;
        return changed;
    }

    /**
     * Mass printing started (17 §4.3 step 10): ACCEPTED → IN_PRODUCTION, recorded by the coordinator - only
     * when no print sample is to be approved. With one, the customer's approval starts it ({@link #sampleApproved}):
     * goods printed in bulk before anyone approved the sample are exactly what BR-24 prevents.
     *
     * @param expectedCompletion the new day, or null to keep the one given on acceptance
     * @throws BusinessException {@code PRODUCTION_ORDER_SAMPLE_REQUIRED}; {@code PRODUCTION_ORDER_STATUS_INVALID}
     */
    public void startProduction(LocalDate expectedCompletion, UUID by, Instant at) {
        requireStatus(ProductionOrderStatus.ACCEPTED, "put in production by hand");
        if (sampleApprovalRequired) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_SAMPLE_REQUIRED, ("Production order %s waits for the "
                    + "customer to approve its print sample: that is what starts mass printing (BR-24)")
                    .formatted(code));
        }
        move(ProductionOrderStatus.IN_PRODUCTION, null, by, at, "put in production");
        this.productionStartedAt = at;
        if (expectedCompletion != null) {
            this.expectedCompletionDate = expectedCompletion;
        }
    }

    /**
     * Round 1 of its print sample was uploaded (17 §4.3 step 9): ACCEPTED → SAMPLE_PENDING. Package-private: only
     * {@link SampleRounds#open} moves it, with the round it opens.
     */
    void awaitSample(UUID by, Instant at) {
        if (!sampleApprovalRequired) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_SAMPLE_NOT_REQUIRED, ("Production order %s has no "
                    + "print sample to approve (BR-24)").formatted(code));
        }
        move(ProductionOrderStatus.SAMPLE_PENDING, "Print sample round 1 uploaded", by, at, "sent its print sample");
    }

    /**
     * The customer approved round {@code round} of its print sample (17 §4.3 steps 9-10): SAMPLE_PENDING →
     * IN_PRODUCTION, mass printing started now. Package-private: only {@link SampleRounds#answer} moves it.
     */
    void sampleApproved(int round, UUID by, Instant at) {
        move(ProductionOrderStatus.IN_PRODUCTION, "Print sample round %d approved by the customer".formatted(round), by,
                at, "put in production");
        this.productionStartedAt = at;
    }

    private static LocalDate requiredDay(LocalDate day) {
        if (day == null) {
            throw invalid("The expected completion day is required (17 §4.3 step 8)");
        }
        return day;
    }

    /**
     * The order's shipping warehouse changed (17 §4.2 step 2): a draft is printed at the new one's only workshop and
     * received there. Where the coordinator has to choose the workshop the draft is cancelled instead, by the caller.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID} when not a draft
     */
    public void moveTo(UUID warehouseId, UUID workshopId) {
        requireStatus(ProductionOrderStatus.DRAFT, "moved to another warehouse");
        this.receivingWarehouseId = Objects.requireNonNull(warehouseId, "warehouseId");
        this.workshopId = Objects.requireNonNull(workshopId, "workshopId");
    }

    /** What it has still to deliver of an order line, in cartons: nothing once it is received, cancelled or closed. */
    public int outstandingCartons(UUID orderLineId) {
        if (!status.open()) {
            return 0;
        }
        return lines.stream().filter(line -> line.orderLineId().equals(orderLineId))
                .mapToInt(line -> line.cartons() - line.receivedCartons()).sum();
    }

    /**
     * Sent and not finished: it counts for an order waiting for stock (17 BR-04). PENDING_APPROVAL is
     * history, but a row of before reads as not sent, as it was.
     */
    public boolean sentAndOpen() {
        return status.open() && status != ProductionOrderStatus.DRAFT
                && status != ProductionOrderStatus.PENDING_APPROVAL;
    }

    /**
     * Whether goods can be received against it now (kltn-docs 03 BR-01, BR-15; 17 §4.3 step 11): mass printing
     * started - IN_PRODUCTION, PARTIALLY_RECEIVED - or it is SENT / ACCEPTED with no print sample to approve, the goods
     * having arrived before the coordinator recorded the start. A sample still to be approved by the customer keeps
     * receipts out: goods printed in bulk to a sample nobody approved are not taken in.
     */
    public boolean receivable() {
        return whyNotReceivable().isEmpty();
    }

    /**
     * Why goods cannot be received against it now, in words for the receiver; empty when they can. Audit P5: SENT or
     * ACCEPTED with a sample to approve has no sample round yet (round 1 moves it to SAMPLE_PENDING), so the customer
     * has nothing to approve - the Production Coordinator uploads round 1 first; saying the customer is waited for
     * sent the receiver to the wrong person.
     */
    public Optional<String> whyNotReceivable() {
        return switch (status) {
            case IN_PRODUCTION, PARTIALLY_RECEIVED -> Optional.empty();
            case SENT, ACCEPTED -> sampleApprovalRequired
                    ? Optional.of(("Production order %s has a print sample to approve and no sample round yet: the "
                    + "Production Coordinator uploads round 1 for the customer to approve; nothing is received against it "
                    + "before (03 BR-15)").formatted(code))
                    : Optional.empty();
            case SAMPLE_PENDING -> Optional.of(("Production order %s waits for the customer to approve its print sample: "
                    + "nothing is received against it before (03 BR-15)").formatted(code));
            case DRAFT, PENDING_APPROVAL -> Optional.of(("Production order %s is %s: it has not been sent to its "
                    + "warehouse (03 BR-01)").formatted(code, status));
            case RECEIVED -> Optional.of("Production order %s is received in full (03 BR-01)".formatted(code));
            case CANCELLED, CLOSED -> Optional.of("Production order %s is %s (03 BR-01)".formatted(code, status));
        };
    }

    /**
     * The message key of {@link #whyNotReceivable} (arguments: the code, the status), so the receiver reads it in their
     * language; null when goods can be received.
     */
    public String notReceivableKey() {
        return switch (status) {
            case IN_PRODUCTION, PARTIALLY_RECEIVED -> null;
            case SENT, ACCEPTED -> sampleApprovalRequired ? "refusal.productionOrder.notReceivable.noSampleRound" : null;
            case SAMPLE_PENDING -> "refusal.productionOrder.notReceivable.samplePending";
            case DRAFT, PENDING_APPROVAL -> "refusal.productionOrder.notReceivable.notSent";
            case RECEIVED -> "refusal.productionOrder.notReceivable.received";
            case CANCELLED, CLOSED -> "refusal.productionOrder.notReceivable.ended";
        };
    }

    /**
     * A receipt counted {@code cartonsByLine} cartons of its lines in (17 §4.3 step 11, 03 §4.1 step 6), each carton of
     * its line's standard count. A production order still SENT or ACCEPTED - goods came before anyone recorded that mass
     * printing started - goes to IN_PRODUCTION first, with the reason (03 BR-15). Then it is RECEIVED once every line is
     * received in full, and PARTIALLY_RECEIVED otherwise: a short receipt never closes it, the rest stays open for the
     * next receipt or for the coordinator to close (03 BR-10). A move to the status it already has records nothing.
     *
     * @param receipt the receipt's number, for the history's reasons
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_RECEIVABLE}; {@code RECEIPT_EXCEEDS_PRODUCTION_ORDER} when
     *         a line would be received beyond what it orders (03 BR-02), every such line named, nothing changed;
     *         {@code VALIDATION_FAILED} for no carton, a line that is not this production order's, or a count under 1
     */
    public void receive(Map<UUID, Integer> cartonsByLine, String receipt, UUID by, Instant at) {
        Optional<String> refused = whyNotReceivable();
        if (refused.isPresent()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE, refused.get())
                    .localized(notReceivableKey(), code, status.name());
        }
        Objects.requireNonNull(cartonsByLine, "cartonsByLine");
        if (cartonsByLine.isEmpty()) {
            throw invalid("A receipt counts in at least one carton");
        }
        List<String> over = new ArrayList<>();
        for (Map.Entry<UUID, Integer> counted : cartonsByLine.entrySet()) {
            Line line = lines.stream().filter(l -> l.id().equals(counted.getKey())).findFirst().orElseThrow(() ->
                    invalid("%s is not a line of production order %s".formatted(counted.getKey(), code)));
            if (counted.getValue() == null || counted.getValue() < 1) {
                throw invalid("A line is received in whole cartons, at least one");
            }
            if (line.receivedCartons() + counted.getValue() > line.cartons()) {
                over.add("%s: %d carton(s) received and %d more, %d ordered".formatted(line.sku(),
                        line.receivedCartons(), counted.getValue(), line.cartons()));
            }
        }
        if (!over.isEmpty()) {
            throw new BusinessException(ErrorCode.RECEIPT_EXCEEDS_PRODUCTION_ORDER, ("Production order %s receives "
                    + "no more cartons than it orders (03 BR-02): %s").formatted(code, String.join("; ", over)));
        }
        if (status == ProductionOrderStatus.SENT || status == ProductionOrderStatus.ACCEPTED) {
            move(ProductionOrderStatus.IN_PRODUCTION, ("Goods arrived on receipt %s before mass printing was recorded "
                    + "(03 BR-15)").formatted(receipt), by, at, "put in production");
            this.productionStartedAt = at;
        }
        List<Line> received = new ArrayList<>();
        lines.forEach(line -> received.add(line.receiving(cartonsByLine.getOrDefault(line.id(), 0))));
        this.lines = received;
        if (lines.stream().allMatch(Line::fullyReceived)) {
            move(ProductionOrderStatus.RECEIVED, "Received in full on receipt %s".formatted(receipt), by, at,
                    "received");
        } else if (status != ProductionOrderStatus.PARTIALLY_RECEIVED) {
            move(ProductionOrderStatus.PARTIALLY_RECEIVED, ("Received in part on receipt %s; the rest stays open "
                    + "(03 BR-10)").formatted(receipt), by, at, "received");
        }
    }

    /** The changes of status since it was read, to be kept; each is handed over once. */
    public List<Change> pullChanges() {
        List<Change> pulled = List.copyOf(changes);
        changes.clear();
        return pulled;
    }

    private void move(ProductionOrderStatus target, String reason, UUID by, Instant at, String what) {
        if (!status.canTransitionTo(target)) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID,
                    "Production order %s is %s and cannot be %s".formatted(code, status, what));
        }
        changes.add(new Change(status, target, reason, Objects.requireNonNull(by, "by"),
                Objects.requireNonNull(at, "at")));
        this.status = target;
    }

    private void requireStatus(ProductionOrderStatus wanted, String what) {
        if (status != wanted) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID,
                    "Production order %s is %s and cannot be %s".formatted(code, status, what));
        }
    }

    private static String required(String value, String message) {
        String text = text(value);
        if (text == null) {
            throw invalid(message);
        }
        return text;
    }

    private static String text(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.strip();
        if (trimmed.length() > TEXT_MAX) {
            throw invalid("A reason or note is at most %d characters".formatted(TEXT_MAX));
        }
        return trimmed;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, message);
    }

    public UUID id() { return id; }
    public String code() { return code; }
    public UUID salesOrderId() { return salesOrderId; }
    public UUID deliveryBatchId() { return deliveryBatchId; }
    public UUID customerId() { return customerId; }
    public UUID receivingWarehouseId() { return receivingWarehouseId; }

    /** The workshop of its warehouse that prints it: the coordinator's choice, fixed once it is sent. */
    public UUID workshopId() { return workshopId; }

    /** The workshop's name as it was when the order was sent; null until then, when the workshop's own name reads. */
    public String workshopName() { return workshopName; }
    public LocalDate needByDate() { return needByDate; }
    public ProductionOrderStatus status() { return status; }
    public boolean sampleApprovalRequired() { return sampleApprovalRequired; }
    public boolean sampleRequiredByDefault() { return sampleRequiredByDefault; }
    public String sampleWaiverReason() { return sampleWaiverReason; }
    public String note() { return note; }
    public UUID drawnUpBy() { return drawnUpBy; }
    public Instant submittedAt() { return submittedAt; }
    public UUID approvedBy() { return approvedBy; }
    public Instant approvedAt() { return approvedAt; }
    public String returnedReason() { return returnedReason; }
    public Instant sentAt() { return sentAt; }
    public UUID sentBy() { return sentBy; }

    /** What the coordinator kept with the acceptance; null when none. */
    public String acceptanceNote() { return acceptanceNote; }
    public Instant productionStartedAt() { return productionStartedAt; }
    public LocalDate expectedCompletionDate() { return expectedCompletionDate; }
    public UUID cancelledBy() { return cancelledBy; }
    public Instant cancelledAt() { return cancelledAt; }
    public String cancellationReason() { return cancellationReason; }
    public UUID closedBy() { return closedBy; }
    public Instant closedAt() { return closedAt; }
    public String closingReason() { return closingReason; }
    public List<Line> lines() { return Collections.unmodifiableList(lines); }
    public long version() { return version; }

    public ProductionOrderKind kind() {
        return makeUpCardId != null ? ProductionOrderKind.MAKE_UP
                : replacement == null ? ProductionOrderKind.STANDARD : ProductionOrderKind.REPLACEMENT;
    }

    /** Rehydration of the card a {@link ProductionOrderKind#MAKE_UP} is for. */
    public ProductionOrder restoreMakeUpCard(UUID cardId) {
        this.makeUpCardId = cardId;
        return this;
    }

    /** P7c: the shortfall card it makes the missing cartons of; empty unless {@link ProductionOrderKind#MAKE_UP}. */
    public Optional<UUID> makeUpCardId() { return Optional.ofNullable(makeUpCardId); }

    /**
     * P7c (owner 12/12/2026; 17 §4.13 step 54a): a DRAFT {@link ProductionOrderKind#MAKE_UP} for the cartons a shortfall
     * card's make-up delivery lacks at its warehouse - of the card's (old) batch, never more than the caller found
     * lacking ({@link #maxCartons} then caps it the same way), no print sample by default: the SKU was produced.
     */
    public static ProductionOrder drawUpMakeUp(String code, UUID salesOrderId, UUID deliveryBatchId, UUID customerId,
                                               UUID receivingWarehouseId, UUID workshopId, LocalDate needByDate,
                                               List<Line> lines, UUID cardId, UUID by, Instant at) {
        ProductionOrder order = drawUp(code, salesOrderId, deliveryBatchId, customerId,
                receivingWarehouseId, workshopId, needByDate, false, lines, by, at);
        order.makeUpCardId = Objects.requireNonNull(cardId, "cardId");
        return order;
    }

    /**
     * It makes again cartons lost since the make-up was carried out (issue #690): unlike a damaged one a lost carton may
     * turn up, so the coordinator says why they are sure it will not. Written once, at the draw-up.
     */
    public void confirmLostCartons(String note, Instant at) {
        if (makeUpCardId == null || note == null || note.isBlank()) {
            throw new IllegalArgumentException("A note on lost cartons is a make-up's, and says something");
        }
        this.lostCartonsNote = note.strip();
        this.lostCartonsConfirmedAt = Objects.requireNonNull(at, "at");
    }

    /** Rehydration of {@link #confirmLostCartons}. */
    public ProductionOrder restoreLostCartons(String note, Instant at) {
        this.lostCartonsNote = note;
        this.lostCartonsConfirmedAt = at;
        return this;
    }

    public String lostCartonsNote() { return lostCartonsNote; }

    /** When the coordinator confirmed what was lost by then; null when it makes no lost carton again. */
    public Instant lostCartonsConfirmedAt() { return lostCartonsConfirmedAt; }

    /** What a replacement makes up; empty for a {@link ProductionOrderKind#STANDARD} one. */
    public Optional<Replacement> replacement() { return Optional.ofNullable(replacement); }
}
