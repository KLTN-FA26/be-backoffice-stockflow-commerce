package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The check session of one task at the carton check and labelling station (team plan 4C-6; kltn-docs 08 §4-§5). The
 * LPN carton the producer packed is the shipping carton (08 BR-02): nothing is opened, packed again, weighed or sealed
 * here. Each carton the task picked gets its SKU's carton-spec size and weight and a shipping label, the labels print
 * as one set, or a carton is removed when damaged; completing - "Đã kiểm thùng" - makes the labelled cartons one
 * shipment. The two scans of the check before XUAT3-KT ({@link #check}, {@link #verifyLabel}) remain, unused by the web,
 * until the mobile app of before stops calling them.
 *
 * <p>The rules, each said again in the database (V20261113000700):</p>
 * <ul>
 *   <li>The session is PENDING until a worker starts it, then IN_PROGRESS; only that worker, or a warehouse manager,
 *       works it (08 BR-06). Completing in full makes it COMPLETED; in part, it stays IN_PROGRESS for the cartons
 *       picked later (08 §4.4 step 8). Its order cancelled, it is CANCELLED. A shipment of it cancelled by the
 *       warehouse manager while it waited for dispatch takes a COMPLETED session back to IN_PROGRESS, for the
 *       replacement cartons to be checked (08 §5.1, 09 §5.1; RTM-RTDCANCEL, 2026-11-19).</li>
 *   <li>A carton is one picked pick line of the task - its LPN, order line, SKU, lot and count - and starts TO_CHECK
 *       (08 §5.2). Only a carton of the task is accepted (BR-05).</li>
 *   <li>A label is issued, with the session's start, for a carton whose SKU's carton spec declares its size and full
 *       weight (BR-07); the label carries them and the volumetric weight D × W × H / divisor (BR-09). A reprint replaces
 *       the label: its version goes up and the old one is void (BR-08).</li>
 *   <li>A damaged carton is REMOVED - from TO_CHECK, CHECKED, or LABELED while in no shipment (08 §5.2) - and goes to
 *       the put-back queue for quarantine (08 §4.2 step 4).</li>
 *   <li>Nobody scans a carton to check it (XUAT3-KT, 04/12/2026): the session's labels print as ONE set
 *       ({@link #printSet}), a lone label prints again on its own ({@link #markPrinted}), and what was printed is the
 *       carton's {@code labelPrintedVersion}. A reprint or an address change raises the label's version past it, so the
 *       carton needs its label printed again. The set is printed again as often as wanted, after the check too, until
 *       the cartons are handed over, with no new label version (owner decision 05/12/2026).</li>
 *   <li>Completing - "Đã kiểm thùng" - checks, in this order (08 §4.4 step 8): the session is IN_PROGRESS; its set was
 *       printed once; every carton not removed and in no shipment has a label of which the current version was printed
 *       (none labelled the old way); the set is not out of date (no carton added, removed or given a new label version
 *       since it was last made, owner decision 05/12/2026); at least one such carton; the units they hold cover what the order still wants, or
 *       a partial completion with a note that the order allows (BR-01). The cartons are then LABELED, {@code checked_at}
 *       and {@code checked_by} set when no scan set them.</li>
 * </ul>
 *
 * <p>Pure domain: no Spring, no JPA. Locks, the order's lock on the first label and the shipment are the service's.</p>
 */
public final class CartonCheck {

    /** Why a carton left the order (08 §5.2 "Removed"). */
    public enum RemovalReason {
        /** Damaged outside (dented, torn, wet), removed by a worker: it goes whole to quarantine (08 §4.2 step 4). */
        DAMAGED,
        /** Its order was cancelled before any carton was labelled: it goes back onto a bin (08 BR-04). */
        ORDER_CANCELLED,
        /**
         * Sales closed the rest of its order while it was not labelled yet (17 §4.8 step 33; owner decision
         * WF4-CLOSE-REST, 2026-11-13): it is no longer wanted and goes back onto a bin through the put-back queue.
         */
        REMAINDER_CLOSED,
        /**
         * The warehouse manager cancelled its shipment while it waited for dispatch, and did not mark it damaged
         * (kltn-docs 09 §5.1 "Cancelled"; owner decision RTM-RTDCANCEL, 2026-11-19): the carton is good, it goes back
         * onto a bin through the put-back queue, and its order line lacks it until a replacement is allocated, picked
         * and checked. A carton of that shipment marked damaged is removed {@link #DAMAGED} instead.
         */
        SHIPMENT_CANCELLED
    }

    /** Why a label was printed again (LC-REPRINT): the optional answer of the worker who prints it. */
    public enum ReprintReason { TORN, LOST, UNREADABLE, SPEC_CHANGED, OTHER }

    /** Which print of a label a history row records. */
    public enum PrintKind { FIRST, REPRINT }

    /** One print of a carton's label, for the store to keep as history ({@code fulfillment.package_label_print}). */
    public record LabelPrint(UUID packageId, String labelCode, int labelVersion, PrintKind kind, ReprintReason reason,
                             UUID printedBy, Instant printedAt) { }

    /**
     * One print of the session's whole set - every label and the print-all sheet - with who printed it and how many
     * cartons' labels it carried ({@code fulfillment.pack_print_set}).
     */
    public record PrintSet(Instant printedAt, UUID printedBy, int cartonCount) { }

    /** What {@link #verifyLabel} did: the carton, and whether it was verified against this label already. */
    public record LabelScan(Carton carton, boolean repeated) { }

    /**
     * A carton the task picked, as the session learns it: the pick line, the LPN it took and what the carton holds.
     *
     * @param quantity the carton's units, its SKU's standard count (08 §4.2 step 3: never opened to count)
     */
    public record PickedCarton(UUID pickLineId, String lpn, UUID orderLineId, String sku, String lotNumber,
                               int quantity) {
        public PickedCarton {
            Objects.requireNonNull(pickLineId, "pickLineId");
            Objects.requireNonNull(lpn, "lpn");
            Objects.requireNonNull(orderLineId, "orderLineId");
            Objects.requireNonNull(sku, "sku");
            if (quantity <= 0) {
                throw new IllegalArgumentException("A carton holds at least one unit");
            }
        }
    }

    /**
     * A SKU's carton spec as the label needs it (kltn-docs 01 BR-03): size in cm, full weight in kg, may it be turned.
     * {@link #measured()} false: no label prints (08 BR-07).
     */
    public record Spec(BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm, BigDecimal weightKg,
                       boolean rotatable) {

        public boolean measured() {
            return positive(lengthCm) && positive(widthCm) && positive(heightCm) && positive(weightKg);
        }

        /**
         * The volumetric weight D × W × H / divisor (08 BR-09), rounded to the gram and never to nothing: the column
         * says a known weight is positive. One rule for the label and for a carton re-measured when its vehicle is
         * planned.
         */
        public BigDecimal dimWeightKg(int divisor) {
            if (divisor <= 0) {
                throw new IllegalArgumentException("The volumetric divisor is positive");
            }
            return lengthCm.multiply(widthCm).multiply(heightCm)
                    .divide(BigDecimal.valueOf(divisor), 3, RoundingMode.HALF_UP).max(SMALLEST_WEIGHT);
        }
    }

    /** What a completion ships: the labelled cartons not shipped yet, and whether it is part of the order. */
    public record Completion(List<Carton> cartons, boolean partial, List<Missing> missing) { }

    /** An order line the labelled cartons do not cover: {@code wanted} units, {@code labeled} of them labelled. */
    public record Missing(UUID orderLineId, String sku, int wanted, int labeled) { }

    /** A scan's outcome: the carton, and whether it was checked already (nothing changed). */
    public record Scan(Carton carton, boolean repeated) { }

    private static final BigDecimal SMALLEST_WEIGHT = new BigDecimal("0.001");

    private final UUID sessionId;
    private final String orderNumber;
    private PackStatus status;
    private Instant startedAt;
    private UUID startedBy;
    private Instant completedAt;
    private UUID completedBy;
    private final List<Carton> cartons;
    private int lastPackageNo;
    private final Set<UUID> changed = new LinkedHashSet<>();
    private final List<LabelPrint> prints = new ArrayList<>();
    /** Every print of the session's set, oldest first. */
    private final List<PrintSet> printSets;
    /** When the label version each carton carries now was issued (its first label, or the reprint that made it). */
    private final Map<UUID, Instant> labelIssuedAt;
    private PrintSet printSetMade;
    private boolean sessionChanged;

    /**
     * @param lastPackageNo the highest package number the order's parcels and cartons use so far: a new carton takes
     *                      the next one, and its label code with it
     */
    public CartonCheck(UUID sessionId, String orderNumber, PackStatus status, Instant startedAt, UUID startedBy,
                       Instant completedAt, UUID completedBy, List<Carton> cartons, int lastPackageNo) {
        this(sessionId, orderNumber, status, startedAt, startedBy, completedAt, completedBy, cartons, lastPackageNo,
                null);
    }

    /**
     * @param lastPrintSet the latest print of the session's set; null when it was never printed (completing is then
     *                     refused, {@code PACK_PRINT_SET_NOT_PRINTED})
     */
    public CartonCheck(UUID sessionId, String orderNumber, PackStatus status, Instant startedAt, UUID startedBy,
                       Instant completedAt, UUID completedBy, List<Carton> cartons, int lastPackageNo,
                       PrintSet lastPrintSet) {
        this(sessionId, orderNumber, status, startedAt, startedBy, completedAt, completedBy, cartons, lastPackageNo,
                lastPrintSet == null ? List.of() : List.of(lastPrintSet), Map.of());
    }

    /**
     * @param printSets     every print of the session's set, oldest first; none while it was never printed
     * @param labelIssuedAt by carton id, when the label version the carton carries now was issued - its first label, or
     *                      the reprint (an address change's included) that made it; what tells a set made before it
     *                      from one made after ({@link #printSetStale()}). A carton missing here counts as issued
     *                      before every print
     */
    public CartonCheck(UUID sessionId, String orderNumber, PackStatus status, Instant startedAt, UUID startedBy,
                       Instant completedAt, UUID completedBy, List<Carton> cartons, int lastPackageNo,
                       List<PrintSet> printSets, Map<UUID, Instant> labelIssuedAt) {
        this.printSets = new ArrayList<>(printSets);
        this.labelIssuedAt = new HashMap<>(labelIssuedAt);
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.orderNumber = Objects.requireNonNull(orderNumber, "orderNumber");
        this.status = Objects.requireNonNull(status, "status");
        this.startedAt = startedAt;
        this.startedBy = startedBy;
        this.completedAt = completedAt;
        this.completedBy = completedBy;
        this.cartons = new ArrayList<>(cartons);
        this.lastPackageNo = lastPackageNo;
    }

    // ------------------------------------------------------------------ the session

    /**
     * Cartons the task picked that the session does not know yet become TO_CHECK (08 §5.2 "[*] → To Check"): at the
     * start, and again for cartons a top-up picked after a partial completion (07 §4.3). A cancelled or completed
     * session takes none.
     *
     * @return the cartons added
     */
    public List<Carton> receive(Collection<PickedCarton> picked, Supplier<UUID> ids) {
        if (status == PackStatus.CANCELLED || status == PackStatus.COMPLETED) {
            return List.of();
        }
        Set<UUID> known = cartons.stream().map(Carton::pickLineId).collect(Collectors.toSet());
        List<Carton> added = new ArrayList<>();
        for (PickedCarton carton : picked) {
            if (known.add(carton.pickLineId())) {
                int number = ++lastPackageNo;
                Carton made = new Carton(ids.get(), number, orderNumber + "-C" + number, carton.pickLineId(),
                        carton.lpn().toUpperCase(Locale.ROOT), carton.orderLineId(), carton.sku(), carton.lotNumber(),
                        carton.quantity());
                cartons.add(made);
                changed.add(made.id);
                added.add(made);
            }
        }
        return added;
    }

    /**
     * A worker starts the session (08 §4.1 step 2): PENDING becomes IN_PROGRESS, with who started it. Started already,
     * it is answered as it is for that worker or a warehouse manager.
     *
     * @return whether this started it
     * @throws BusinessException {@code PACKING_TAKEN} for anyone else; {@code PACK_STATE_CONFLICT} once cancelled
     */
    public boolean start(UUID actor, boolean manager, Instant now) {
        switch (status) {
            case PENDING -> {
                status = PackStatus.IN_PROGRESS;
                startedAt = Objects.requireNonNull(now, "now");
                startedBy = Objects.requireNonNull(actor, "actor");
                sessionChanged = true;
                return true;
            }
            case IN_PROGRESS -> {
                requireOwner(actor, manager);
                return false;
            }
            case COMPLETED -> {
                return false;
            }
            default -> throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT,
                    "The check of order %s was cancelled with the order".formatted(orderNumber));
        }
    }

    /**
     * A warehouse manager hands the session to another worker (08 BR-12): the new worker becomes who started it, so
     * from now on only they (and a manager) work it (BR-06). The cartons, the shipments and the status stay as they
     * are, and so does when the session started.
     *
     * @return who held it before
     * @throws BusinessException {@code PACK_STATE_CONFLICT} unless IN_PROGRESS, or when the worker already holds it
     */
    public UUID reassign(UUID to) {
        Objects.requireNonNull(to, "to");
        if (status != PackStatus.IN_PROGRESS) {
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT,
                    "Only a check in progress can be handed over; the check of order %s is %s"
                            .formatted(orderNumber, status));
        }
        if (to.equals(startedBy)) {
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT,
                    "The check of order %s is already held by that worker".formatted(orderNumber));
        }
        UUID before = startedBy;
        startedBy = to;
        sessionChanged = true;
        return before;
    }

    /**
     * Only while IN_PROGRESS, and only by the worker who started it or a warehouse manager (08 BR-06).
     *
     * @throws BusinessException {@code PACK_STATE_CONFLICT}; {@code PACKING_TAKEN}
     */
    public void requireWorkable(UUID actor, boolean manager) {
        if (status != PackStatus.IN_PROGRESS) {
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT, status == PackStatus.PENDING
                    ? "Start the check of order %s first".formatted(orderNumber)
                    : "The check of order %s is %s".formatted(orderNumber, status));
        }
        requireOwner(actor, manager);
    }

    /**
     * A station scan (an LPN, or a label's code): as {@link #requireWorkable}, but a COMPLETED session answers
     * {@code PACKING_SESSION_COMPLETED} - a carton whose label was printed again after the check needs no station
     * confirmation, loading verifies the latest label.
     */
    public void requireScannable(UUID actor, boolean manager) {
        if (status == PackStatus.COMPLETED) {
            throw new BusinessException(ErrorCode.PACKING_SESSION_COMPLETED,
                    "The check of order %s is completed: scan the new label when loading".formatted(orderNumber));
        }
        requireWorkable(actor, manager);
    }

    /**
     * A label is printed again while the session is IN_PROGRESS or once it is COMPLETED, until the carton leaves - and,
     * either way, only by the worker who started it or a warehouse manager (08 BR-06: the starter alone carries on the
     * session; completing it hands nobody else the right to void its labels).
     *
     * @throws BusinessException {@code PACK_STATE_CONFLICT} while PENDING or once CANCELLED; {@code PACKING_TAKEN}
     */
    public void requireReprintable(UUID actor, boolean manager) {
        if (status == PackStatus.PENDING) {
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT,
                    "Start the check of order %s first".formatted(orderNumber));
        }
        if (status == PackStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT,
                    "The check of order %s was cancelled with its order".formatted(orderNumber));
        }
        requireOwner(actor, manager);
    }

    /**
     * The set is printed by anyone who works at the station (no owner check, unlike a reprint), while the session is
     * running or done: only a session not started yet, or cancelled with its order, has nothing to print.
     *
     * @throws BusinessException {@code PACK_STATE_CONFLICT} while PENDING or once CANCELLED
     */
    public void requirePrintable() {
        if (status == PackStatus.PENDING) {
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT,
                    "Start the check of order %s first".formatted(orderNumber));
        }
        if (status == PackStatus.CANCELLED) {
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT,
                    "The check of order %s was cancelled with its order".formatted(orderNumber));
        }
    }

    // ------------------------------------------------------------------ cartons

    /**
     * The LPN of a carton is scanned (08 §4.2 step 3): a carton of this task TO_CHECK becomes CHECKED. One CHECKED or
     * LABELED already is answered as it is (BR-05).
     *
     * @throws BusinessException {@code CARTON_NOT_IN_TASK} for any other LPN; {@code PACK_STATE_CONFLICT} for a carton
     *         removed
     */
    public Scan check(String lpn, UUID actor, Instant now) {
        Carton carton = carton(lpn).orElse(null);
        if (carton == null) {
            if (isLabelCodeOfSession(lpn)) {
                throw new BusinessException(ErrorCode.LABEL_SCANNED_AS_LPN,
                        "%s is the code of a shipping label: the first field takes the carton's LPN".formatted(
                                lpn == null ? "" : lpn.trim()));
            }
            carton = requireCarton(lpn);
        }
        if (carton.status == PackageStatus.CHECKED || carton.status == PackageStatus.LABELED) {
            return new Scan(carton, true);
        }
        if (carton.status == PackageStatus.REMOVED) {
            throw removed(carton);
        }
        carton.status = PackageStatus.CHECKED;
        carton.checkedAt = now;
        carton.checkedBy = Objects.requireNonNull(actor, "actor");
        changed.add(carton.id);
        return new Scan(carton, false);
    }

    /** Whether the scanned text is the code of a label of this session (with or without its version). */
    private boolean isLabelCodeOfSession(String scanned) {
        String code = ShippingLabelCode.parse(scanned).labelCode();
        return cartons.stream().anyMatch(c -> c.labelCode.equalsIgnoreCase(code));
    }

    /**
     * Issues the shipping labels of the cartons named, or of every carton that has none (08 §4.3; owner decision
     * LC-IN-0212, LC-MOBPHAT-0212: when the check session starts, whoever starts it): each gets the size, full weight and may-rotate flag of the carton it
     * was received in, its volumetric weight, and label version 1. The carton's status does not change - it is LABELED
     * only when its LPN and its label's code are both scanned ({@link #verifyLabel}) - and nothing is locked: the order
     * locks when the first carton is LABELED (owner decision LC-Q2). A carton that has a label is left as it is, so asking
     * again labels nothing more and answers by an empty list. All or nothing: any SKU without a measured spec stops
     * every label.
     *
     * @param specs   the carton spec of each carton, by LPN (the carton it was received in); missing or not measured
     *                means no spec
     * @param divisor the volumetric divisor (08 BR-09, 6000 by default)
     * @return the cartons labelled now; none on a retry
     * @throws BusinessException {@code CARTON_NOT_IN_TASK}; {@code PACK_STATE_CONFLICT} for one removed;
     *         {@code CARTON_SPEC_UNMEASURED} naming the SKUs
     */
    public List<Carton> label(Collection<String> lpns, Map<String, Spec> specs, int divisor, UUID actor,
                              Instant now) {
        List<Carton> chosen;
        if (lpns == null || lpns.isEmpty()) {
            chosen = cartons.stream().filter(c -> c.labelVersion == 0 && c.status != PackageStatus.REMOVED).toList();
        } else {
            Map<UUID, Carton> named = new LinkedHashMap<>();
            for (String lpn : lpns) {
                Carton carton = requireCarton(lpn);
                if (carton.status == PackageStatus.REMOVED) {
                    throw removed(carton);
                }
                named.put(carton.id, carton);
            }
            chosen = named.values().stream().filter(c -> c.labelVersion == 0).toList();
        }
        Set<String> unmeasured = new TreeSet<>();
        chosen.forEach(c -> {
            Spec spec = specs.get(c.lpn);
            if (spec == null || !spec.measured()) {
                unmeasured.add(c.sku);
            }
        });
        if (!unmeasured.isEmpty()) {
            throw new BusinessException(ErrorCode.CARTON_SPEC_UNMEASURED, ("The carton spec of %s declares no size or "
                    + "full weight: a warehouse manager completes it on the item, then the labels print")
                    .formatted(String.join(", ", unmeasured)), unmeasured.stream()
                    .map(sku -> new FieldError("sku", sku, "CartonSpecUnmeasured")).toList());
        }
        for (Carton carton : chosen) {
            carton.measure(specs.get(carton.lpn), divisor);
            carton.labelVersion = 1;
            carton.labeledAt = now;
            carton.labeledBy = Objects.requireNonNull(actor, "actor");
            labelIssuedAt.put(carton.id, now);
            changed.add(carton.id);
            prints.add(new LabelPrint(carton.id, carton.labelCode, 1, PrintKind.FIRST, null, actor, now));
        }
        return chosen;
    }

    /**
     * The second scan of the check (owner decisions LC-KHOP-0212, LC-Q1, 2026-12-02): the code on a carton's shipping
     * label, after its LPN. It must be the code of the label of THAT carton - the carton whose LPN is given - at its
     * latest version; a carton whose LPN was not scanned yet is refused ({@code LPN_NOT_SCANNED_FIRST}). Then the carton is LABELED, "checked", and
     * the version scanned is recorded. The same label again answers as it is.
     *
     * <p>Refused, in this order: {@code CARTON_NOT_IN_TASK}; {@code PACK_STATE_CONFLICT} for a removed carton;
     * {@code LABEL_NOT_PRINTED}; {@code LPN_NOT_SCANNED_FIRST} for a carton still TO_CHECK; {@code LPN_SCANNED_AS_LABEL} for the LPN of a carton of the session;
     * {@code LABEL_NOT_IN_SESSION} for a code that is no label of the session (or a version never printed);
     * {@code LABEL_CARTON_REMOVED}; {@code LABEL_VOIDED} for an older version, with {@code currentVersion};
     * {@code LABEL_NOT_FOR_CARTON} for the label of another carton, with its {@code lpn}; {@code LABEL_REPRINT_NEEDED}
     * for a carton labelled the old way. A code without {@code -V<n>} is read as the latest version (LC-Q5).</p>
     */
    public LabelScan verifyLabel(String lpn, String scanned, UUID actor, Instant now) {
        Carton carton = requireCarton(lpn);
        if (carton.status == PackageStatus.REMOVED) {
            throw removed(carton);
        }
        if (carton.labelVersion == 0) {
            throw new BusinessException(ErrorCode.LABEL_NOT_PRINTED,
                    "Carton %s has no shipping label yet: print the labels first".formatted(carton.lpn));
        }
        if (carton.status == PackageStatus.TO_CHECK) {
            // LC-LPN-FIRST (owner decision, 2026-12-02): the carton's LPN is scanned first, in this session; the label
            // scan no longer checks the carton by itself.
            throw new BusinessException(ErrorCode.LPN_NOT_SCANNED_FIRST,
                    "Scan the LPN of carton %s first, then its shipping label".formatted(carton.lpn));
        }
        String text = scanned == null ? "" : scanned.trim();
        if (cartons.stream().anyMatch(c -> c.lpn.equalsIgnoreCase(text))) {
            throw new BusinessException(ErrorCode.LPN_SCANNED_AS_LABEL,
                    "%s is a carton's LPN: the second field takes the code of the shipping label".formatted(text));
        }
        ShippingLabelCode.Parsed code = ShippingLabelCode.parse(text);
        Carton owner = cartons.stream().filter(c -> c.labelCode.equalsIgnoreCase(code.labelCode()) && c.labelVersion > 0)
                .findFirst().orElseThrow(() -> new BusinessException(ErrorCode.LABEL_NOT_IN_SESSION,
                        "%s is not a shipping label of order %s".formatted(text, orderNumber)));
        if (owner.status == PackageStatus.REMOVED) {
            throw new BusinessException(ErrorCode.LABEL_CARTON_REMOVED,
                    "The carton of label %s was removed from order %s".formatted(text, orderNumber));
        }
        if (code.version() != null && code.version() > owner.labelVersion) {
            throw new BusinessException(ErrorCode.LABEL_NOT_IN_SESSION,
                    "%s is not a shipping label printed for order %s".formatted(text, orderNumber));
        }
        if (code.version() != null && code.version() < owner.labelVersion) {
            throw new BusinessException(ErrorCode.LABEL_VOIDED, ("Label %s was replaced by version %d: use the newest "
                    + "label and peel the old one off").formatted(text, owner.labelVersion), List.of(),
                    Map.of("currentVersion", owner.labelVersion));
        }
        if (owner != carton) {
            throw new BusinessException(ErrorCode.LABEL_NOT_FOR_CARTON,
                    "Label %s belongs to carton %s, not to %s".formatted(text, owner.lpn, carton.lpn), List.of(),
                    Map.of("lpn", owner.lpn, "expectedLabelCode", carton.labelBarcode()));
        }
        if (carton.legacyLabel) {
            throw new BusinessException(ErrorCode.LABEL_REPRINT_NEEDED,
                    "Carton %s was labelled the old way: print its label again first".formatted(carton.lpn));
        }
        if (carton.labelVerified()) {
            return new LabelScan(carton, true);
        }
        carton.status = PackageStatus.LABELED;
        carton.labelVerifiedVersion = carton.labelVersion;
        carton.labelVerifiedAt = now;
        carton.labelVerifiedBy = Objects.requireNonNull(actor, "actor");
        changed.add(carton.id);
        return new LabelScan(carton, false);
    }

    /**
     * A label torn or lost is printed again (08 §4.3 step 7, BR-08), for any carton that has a label and is not removed:
     * its label version goes up, so the old label is void, and the carton needs the new one printed before the check is
     * done ({@link #markPrinted}; XUAT3-KT: nothing is scanned again). Its size and weight follow the carton spec as it
     * is now unless a load plan or a vehicle holds it
     * (08 edge case: a spec corrected after the check applies when the label is printed again or the vehicle is
     * planned). A carton of a shipment waiting for dispatch is planned later, so it takes the corrected size; a planned
     * one keeps what its layout was computed from, which the database also refuses to change under the plan.
     *
     * <p>Retry-safe with {@code fromVersion}: the label is printed from the answer, so a call repeated after it worked
     * must not void the sticker it just produced.</p>
     *
     * @param spec        its SKU's carton spec now; null or not measured keeps the measures it has
     * @param planned     a load plan or a vehicle holds the carton: its measures stay
     * @param fromVersion the version on the label being replaced; when the carton is past it already the reprint was
     *                    done (a retry) and nothing changes. Null: always a new version
     * @param reason      why, when the worker says (kept in the print history)
     * @throws BusinessException {@code CARTON_NOT_IN_TASK}; {@code LABEL_NOT_PRINTED} for a carton with no label;
     *         {@code PACK_STATE_CONFLICT} for one removed
     */
    public Carton reprint(String lpn, Spec spec, int divisor, boolean planned, Integer fromVersion) {
        return reprint(lpn, null, spec, divisor, planned, fromVersion, null, Instant.EPOCH);
    }

    /** As the full call, for a reprint whose reason and printer the caller does not name (tests of the carton's rules). */
    public Carton reprint(String lpn, ReprintReason reason, Spec spec, int divisor, boolean planned,
                          Integer fromVersion, UUID actor, Instant now) {
        Carton carton = requireCarton(lpn);
        if (carton.status == PackageStatus.REMOVED) {
            throw removed(carton);
        }
        if (carton.labelVersion == 0) {
            throw new BusinessException(ErrorCode.LABEL_NOT_PRINTED,
                    "Carton %s has no shipping label yet: print the labels first".formatted(carton.lpn));
        }
        if (fromVersion != null && carton.labelVersion > fromVersion) {
            return carton;
        }
        if (!planned && spec != null && spec.measured()) {
            carton.measure(spec, divisor);
        }
        carton.labelVersion++;
        carton.legacyLabel = false;
        labelIssuedAt.put(carton.id, now);
        changed.add(carton.id);
        prints.add(new LabelPrint(carton.id, carton.labelCode, carton.labelVersion, PrintKind.REPRINT, reason, actor,
                now));
        return carton;
    }

    /**
     * A carton damaged outside is taken out of the order (08 §4.2 step 4): REMOVED, its label void if it had one; it
     * goes to the put-back queue and from there whole into quarantine. Removed already, it is answered as it is.
     *
     * @throws BusinessException {@code CARTON_NOT_IN_TASK}; {@code PACKAGE_SHIPPED} for one in a shipment already
     */
    public Carton remove(String lpn, String note, UUID actor, Instant now) {
        Carton carton = requireCarton(lpn);
        if (carton.status == PackageStatus.REMOVED) {
            return carton;
        }
        if (carton.shipmentId != null) {
            throw new BusinessException(ErrorCode.PACKAGE_SHIPPED, ("Carton %s is in a shipment already; it leaves "
                    + "the order only through the shipment").formatted(carton.lpn));
        }
        carton.removeFor(RemovalReason.DAMAGED, note, Objects.requireNonNull(actor, "actor"), now);
        changed.add(carton.id);
        return carton;
    }

    // ------------------------------------------------------------------ printing

    /** As {@link #printSet(UUID, Instant, Set)} for a session none of whose shipments waits at dispatch. */
    public List<Carton> printSet(UUID actor, Instant now) {
        return printSet(actor, now, Set.of());
    }

    /**
     * The session's set is printed (XUAT3-KT): the labels of every carton that is not removed and not handed over - in
     * no shipment, or in one still waiting at dispatch - at the version each has now, and the print-all sheet. Each of
     * those cartons now has its current label version printed (who, when) and the session has a print of its set on
     * record - what completing asks for. Printed again, it is another print of the same set, as many times as wanted,
     * "Đã kiểm thùng" done or not, and after the handover too ({@link #printable}; owner decision 05/12/2026): no label
     * version goes up and no label is voided, the print is only recorded. The cartons added since are included, a carton whose label
     * was printed again is printed at its new version, and a carton removed since is left out - which is what makes a
     * set that is out of date ({@link #printSetStale()}) current again.
     *
     * <p>The labels are issued first ({@link #label}, with no carton named): a carton with no label cannot be printed.</p>
     *
     * @param waitingShipments the session's shipments still waiting at dispatch (READY_TO_DISPATCH): their cartons are
     *                         not handed over yet, so their labels print with the set (LC-INALL2)
     * @return the cartons printed, in carton order
     * @throws BusinessException {@code PACK_STATE_CONFLICT} while PENDING or once CANCELLED; {@code LABEL_NOT_PRINTED}
     *         when no carton has a label
     */
    public List<Carton> printSet(UUID actor, Instant now, Set<UUID> waitingShipments) {
        requirePrintable();
        Objects.requireNonNull(waitingShipments, "waitingShipments");
        List<Carton> toPrint = printable(waitingShipments);
        if (toPrint.isEmpty()) {
            throw new BusinessException(ErrorCode.LABEL_NOT_PRINTED,
                    "No carton of order %s has a shipping label to print".formatted(orderNumber));
        }
        markPrinted(toPrint, actor, now);
        printSetMade = new PrintSet(now, Objects.requireNonNull(actor, "actor"), toPrint.size());
        printSets.add(printSetMade);
        return toPrint;
    }

    /**
     * The cartons the set prints, in carton order: every carton not removed that has a label and is not handed over yet -
     * in no shipment, or in one still waiting at dispatch. Once every one of them is handed over, the set prints them all
     * again, a copy of what left (owner decision 05/12/2026: "Xem / In / Tải mã vận đơn" stay available after the
     * handover too), still at the version each carries.
     *
     * @param waitingShipments the session's shipments still waiting at dispatch
     */
    public List<Carton> printable(Set<UUID> waitingShipments) {
        List<Carton> labelled = cartons.stream()
                .filter(c -> c.status != PackageStatus.REMOVED && c.labelVersion > 0)
                .sorted(java.util.Comparator.comparingInt(Carton::packageNo)).toList();
        List<Carton> notHandedOver = labelled.stream()
                .filter(c -> c.shipmentId == null || waitingShipments.contains(c.shipmentId)).toList();
        return notHandedOver.isEmpty() ? labelled : notHandedOver;
    }

    /**
     * These cartons' labels were printed on their own (the label download for a lone carton, or the cartons received
     * after the set): each now has the version it carries printed, by {@code actor}, at {@code now}.
     *
     * @throws IllegalArgumentException for a carton with no label or one removed: nothing was printed for it
     */
    public void markPrinted(Collection<Carton> printed, UUID actor, Instant now) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(now, "now");
        for (Carton carton : printed) {
            if (carton.labelVersion == 0 || carton.status == PackageStatus.REMOVED) {
                throw new IllegalArgumentException("Nothing was printed for carton " + carton.lpn);
            }
            carton.labelPrintedVersion = carton.labelVersion;
            carton.labelPrintedAt = now;
            carton.labelPrintedBy = actor;
            changed.add(carton.id);
        }
    }

    // ------------------------------------------------------------------ completing

    /**
     * What completing - "Đã kiểm thùng" - would ship, checked in the order of 08 §4.4 step 8 as changed by XUAT3-KT.
     * Cartons are not scanned: the labels' print is the check.
     *
     * @param wanted         per order line, the units the order still wants of this task: its quantity less what was
     *                       closed (17 §4.6); every line of the order, even one with no carton
     * @param skus           the SKU of each order line, for the messages
     * @param partialAllowed Sales allowed partial delivery on the order (17 BR-15)
     * @throws BusinessException {@code PACK_STATE_CONFLICT}; {@code PACK_PRINT_SET_NOT_PRINTED} while the set was never
     *         printed; {@code LABEL_NOT_PRINTED} for a carton with no label; {@code LABEL_REPRINT_NEEDED} for a carton
     *         labelled the old way or whose current label version was not printed; {@code PACK_NOTHING_TO_SHIP};
     *         {@code PACKING_INCOMPLETE} when the cartons fall short and no partial completion is asked;
     *         {@code PACK_PARTIAL_NOT_ALLOWED}; {@code VALIDATION_FAILED} for a partial completion without a note
     */
    public Completion complete(boolean partialRequested, String note, boolean partialAllowed,
                               Map<UUID, Integer> wanted, Map<UUID, String> skus) {
        if (status != PackStatus.IN_PROGRESS) {
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT, "The check of order %s is %s"
                    .formatted(orderNumber, status));
        }
        if (printSets.isEmpty()) {
            throw new BusinessException(ErrorCode.PACK_PRINT_SET_NOT_PRINTED,
                    "Print the set of labels of order %s first".formatted(orderNumber));
        }
        List<Carton> toShip = cartons.stream()
                .filter(c -> c.status != PackageStatus.REMOVED && c.shipmentId == null).toList();
        List<Carton> unlabelled = toShip.stream().filter(c -> c.labelVersion == 0).toList();
        if (!unlabelled.isEmpty()) {
            throw new BusinessException(ErrorCode.LABEL_NOT_PRINTED, "%d carton(s) have no shipping label yet: %s"
                    .formatted(unlabelled.size(), unlabelled.stream().map(Carton::lpn)
                            .collect(Collectors.joining(", "))), unlabelled.stream()
                    .map(c -> new FieldError("cartons[" + c.lpn + "]", c.status.name(), "LabelNotPrinted")).toList());
        }
        List<Carton> unprinted = toShip.stream().filter(Carton::needsReprint).toList();
        if (!unprinted.isEmpty()) {
            // A label printed again, a new label after an address change or a carton labelled the old way: its current
            // label is printed before the check is done (08 BR-08).
            throw new BusinessException(ErrorCode.LABEL_REPRINT_NEEDED, ("%d carton(s) need their label printed: %s")
                    .formatted(unprinted.size(), unprinted.stream().map(Carton::lpn).collect(Collectors.joining(", "))),
                    unprinted.stream().map(c -> new FieldError("cartons[" + c.lpn + "]", c.status.name(),
                            "LabelReprintNeeded")).toList());
        }
        if (printSetStale()) {
            // A carton added, removed or given a new label version since the set was made: the set is made again before
            // the check is done (owner decision 05/12/2026), so the sheet and the labels match the cartons that ship.
            throw new BusinessException(ErrorCode.PACK_PRINT_SET_STALE, ("The set of labels of order %s is out of "
                    + "date: a carton was added, removed or given a new label since it was made; make it again")
                    .formatted(orderNumber));
        }
        if (toShip.isEmpty()) {
            throw new BusinessException(ErrorCode.PACK_NOTHING_TO_SHIP,
                    "No carton of order %s is waiting to ship".formatted(orderNumber));
        }
        List<Missing> missing = new ArrayList<>();
        wanted.forEach((line, units) -> {
            int covered = unitsOf(line, toShip);
            if (covered < units) {
                missing.add(new Missing(line, skus.get(line), units, covered));
            }
        });
        if (!missing.isEmpty()) {
            if (!partialRequested) {
                throw new BusinessException(ErrorCode.PACKING_INCOMPLETE, "Cartons are missing: " + missing.stream()
                        .map(m -> "%s %d of %d labelled".formatted(m.sku(), m.labeled(), m.wanted()))
                        .collect(Collectors.joining(", ")) + "; complete in part if the order allows it",
                        missing.stream().map(m -> new FieldError("lines[" + m.orderLineId() + "]",
                                "%d of %d labelled".formatted(m.labeled(), m.wanted()), "Missing")).toList());
            }
            if (!partialAllowed) {
                throw new BusinessException(ErrorCode.PACK_PARTIAL_NOT_ALLOWED, ("Order %s does not allow partial "
                        + "delivery: label every carton, or ask Sales to allow partial delivery on the order")
                        .formatted(orderNumber));
            }
            if (note == null || note.isBlank()) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A partial completion says why",
                        List.of(FieldError.of("note", "required for a partial completion")));
            }
        }
        return new Completion(toShip, !missing.isEmpty(), List.copyOf(missing));
    }

    /**
     * The units the order line has in the cartons that ship now and in those labelled before (shipped already): what a
     * completion covers of what the order wants.
     */
    private int unitsOf(UUID orderLineId, List<Carton> toShip) {
        return cartons.stream().filter(c -> c.orderLineId.equals(orderLineId)
                && (c.status == PackageStatus.LABELED || toShip.contains(c))).mapToInt(Carton::quantity).sum();
    }

    /**
     * The completion's cartons are in {@code shipmentId} now, and LABELED - "checked", the print being the check - with
     * {@code checked_at} and {@code checked_by} set when no scan did (the database asks them of a LABELED carton).
     * With nothing the order wants left, the session is COMPLETED (08 §5.1); otherwise it stays IN_PROGRESS for the rest.
     */
    public void ship(Completion completion, UUID shipmentId, UUID actor, Instant now) {
        Objects.requireNonNull(shipmentId, "shipmentId");
        completion.cartons().forEach(carton -> {
            carton.shipmentId = shipmentId;
            if (carton.status != PackageStatus.LABELED) {
                carton.status = PackageStatus.LABELED;
            }
            if (carton.checkedAt == null) {
                carton.checkedAt = now;
                carton.checkedBy = Objects.requireNonNull(actor, "actor");
            }
            changed.add(carton.id);
        });
        if (!completion.partial()) {
            status = PackStatus.COMPLETED;
            completedAt = now;
            completedBy = actor;
            sessionChanged = true;
        }
    }

    /**
     * The order was cancelled (08 BR-04): every carton not in a shipment, and every carton of a shipment the
     * cancellation cancelled, is REMOVED for that reason - they go back onto a bin through the put-back queue - and the
     * session is CANCELLED. A carton taken out of a cancelled shipment leaves it ({@code shipment_id} cleared): a REMOVED
     * carton is in no shipment ({@code ck_package_shipped}). A shipment that did not cancel - part of it already left on
     * a vehicle - keeps its cartons. The order refuses a cancellation once a carton is labelled, so normally no label is
     * voided here.
     *
     * @param cancelledShipments the session's shipments the cancellation cancelled
     * @return the cartons removed
     */
    public List<Carton> cancel(Instant now, Set<UUID> cancelledShipments) {
        return cancel(now, cancelledShipments, RemovalReason.ORDER_CANCELLED, null);
    }

    /**
     * As {@link #cancel(Instant, Set)}, the cartons removed for {@code reason} by {@code actor}: the rest of the order
     * closed while nothing of this task was labelled (WF4-CLOSE-REST) cancels the whole session the same way.
     */
    public List<Carton> cancel(Instant now, Set<UUID> cancelledShipments, RemovalReason reason, UUID actor) {
        Objects.requireNonNull(reason, "reason");
        List<Carton> removed = new ArrayList<>();
        for (Carton carton : cartons) {
            boolean free = carton.shipmentId == null || cancelledShipments.contains(carton.shipmentId);
            if (carton.status != PackageStatus.REMOVED && free) {
                carton.shipmentId = null;
                carton.removeFor(reason, null, actor, now);
                changed.add(carton.id);
                removed.add(carton);
            }
        }
        if (status != PackStatus.CANCELLED) {
            status = PackStatus.CANCELLED;
            sessionChanged = true;
        }
        return removed;
    }

    /**
     * Sales closed the rest of the order while cartons of this session are labelled (17 §4.8 step 33; owner decision
     * WF4-CLOSE-REST, 2026-11-13): the labelled cartons - in a shipment waiting at dispatch, or not in one yet - stay and
     * are delivered; every carton not labelled - TO_CHECK or CHECKED - is REMOVED for {@link RemovalReason#REMAINDER_CLOSED}
     * and goes back onto a bin through the put-back queue. With no labelled carton left to ship the session is
     * COMPLETED; otherwise it stays IN_PROGRESS, for those cartons to be completed into a shipment. A cancelled or
     * completed session is left as it is.
     *
     * @return the cartons removed
     */
    public List<Carton> closeRest(UUID actor, Instant now) {
        Objects.requireNonNull(now, "now");
        if (status == PackStatus.CANCELLED || status == PackStatus.COMPLETED) {
            return List.of();
        }
        List<Carton> removed = new ArrayList<>();
        for (Carton carton : cartons) {
            if ((carton.status == PackageStatus.TO_CHECK || carton.status == PackageStatus.CHECKED)
                    && carton.shipmentId == null) {
                carton.removeFor(RemovalReason.REMAINDER_CLOSED, null, actor, now);
                changed.add(carton.id);
                removed.add(carton);
            }
        }
        boolean toShip = cartons.stream().anyMatch(c -> c.status == PackageStatus.LABELED && c.shipmentId == null);
        if (!toShip && status == PackStatus.IN_PROGRESS) {
            status = PackStatus.COMPLETED;
            completedAt = now;
            completedBy = actor;
            sessionChanged = true;
        }
        return removed;
    }

    /**
     * The warehouse manager cancelled one of this session's shipments while it waited for dispatch (kltn-docs 09 §5.1
     * "Cancelled"; owner decision RTM-RTDCANCEL, 2026-11-19). Every carton of it leaves the shipment and the order:
     * those in {@code damaged} are REMOVED as {@link RemovalReason#DAMAGED} and go into quarantine, the others as
     * {@link RemovalReason#SHIPMENT_CANCELLED} and go back onto a bin - both through the put-back queue, their labels
     * void (08 §5.2 "Removed"). The order lines lack them now, as for a carton removed at the station (08 §4.2 step 4).
     * A COMPLETED session goes back to IN_PROGRESS (08 §5.1 "Completed → In Progress"), so the replacement cartons the
     * task picks are received, checked and completed into a new shipment; one IN_PROGRESS stays so.
     *
     * @param damaged the cartons (package ids) the warehouse manager marked damaged; each must be one of the shipment's
     * @param note    why the shipment was cancelled, kept on every carton removed
     * @return the cartons removed
     * @throws BusinessException {@code PACK_STATE_CONFLICT} for a session cancelled with its order;
     *         {@code SHIPMENT_STATE_CONFLICT} when no carton of the session is in that shipment;
     *         {@code VALIDATION_FAILED} for a damaged carton that is not in the shipment
     */
    public List<Carton> cancelShipment(UUID shipmentId, Set<UUID> damaged, String note, UUID actor, Instant now) {
        Objects.requireNonNull(shipmentId, "shipmentId");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(now, "now");
        if (status == PackStatus.CANCELLED || status == PackStatus.PENDING) {
            throw new BusinessException(ErrorCode.PACK_STATE_CONFLICT, "The check of order %s is %s"
                    .formatted(orderNumber, status));
        }
        List<Carton> shipped = cartons.stream().filter(c -> shipmentId.equals(c.shipmentId)).toList();
        if (shipped.isEmpty()) {
            throw new BusinessException(ErrorCode.SHIPMENT_STATE_CONFLICT,
                    "No carton of order %s is in this shipment".formatted(orderNumber));
        }
        Set<UUID> inShipment = shipped.stream().map(Carton::id).collect(Collectors.toSet());
        List<FieldError> strangers = damaged.stream().filter(id -> !inShipment.contains(id))
                .map(id -> new FieldError("damagedPackageIds", id.toString(), "NotInShipment")).toList();
        if (!strangers.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Only a carton of the shipment is marked damaged", strangers);
        }
        for (Carton carton : shipped) {
            carton.shipmentId = null;
            carton.removeFor(damaged.contains(carton.id) ? RemovalReason.DAMAGED : RemovalReason.SHIPMENT_CANCELLED,
                    note, actor, now);
            changed.add(carton.id);
        }
        if (status == PackStatus.COMPLETED) {
            status = PackStatus.IN_PROGRESS;
            completedAt = null;
            completedBy = null;
            sessionChanged = true;
        }
        return shipped;
    }

    /** Whether a carton of the session is labelled - shipped or not: what the closure of the rest keeps. */
    public boolean anyLabeled() {
        return cartons.stream().anyMatch(c -> c.status == PackageStatus.LABELED);
    }

    // ------------------------------------------------------------------ reading

    /** Units of the order line in LABELED cartons, shipped or not. */
    public int labeledUnitsOf(UUID orderLineId) {
        return cartons.stream().filter(c -> c.status == PackageStatus.LABELED && c.orderLineId.equals(orderLineId))
                .mapToInt(Carton::quantity).sum();
    }

    /**
     * The carton of the session with this LPN. A good carton of a shipment cancelled before dispatch goes back onto a
     * bin and may be allocated and picked again for the same order as a replacement (RTM-RTDCANCEL): the session then
     * holds it twice - the REMOVED carton of its first pick line and the new one of its replacement line - and the live
     * one answers.
     */
    public Optional<Carton> carton(String lpn) {
        String wanted = lpn == null ? "" : lpn.trim().toUpperCase(Locale.ROOT);
        return cartons.stream().filter(c -> c.lpn.equals(wanted))
                .min(java.util.Comparator.comparing((Carton c) -> c.status == PackageStatus.REMOVED));
    }

    /** Unmodifiable: cartons change through this aggregate's methods only. */
    public List<Carton> cartons() {
        return Collections.unmodifiableList(cartons);
    }

    /** The label prints made since the session was loaded, for the store to keep as history. */
    public List<LabelPrint> printsMade() {
        return List.copyOf(prints);
    }

    /** The latest print of the session's set, or null when it was never printed. */
    public PrintSet lastPrintSet() { return printSets.isEmpty() ? null : printSets.get(printSets.size() - 1); }

    /** Every print of the session's set, oldest first: who printed it, when, how many labels (append-only). */
    public List<PrintSet> printSets() { return List.copyOf(printSets); }

    /**
     * The set is out of date (owner decision 05/12/2026, derived, nothing stored): it was printed, and since its latest
     * print a carton was added (it has no label yet, or its first label was issued later), a carton was removed (damaged,
     * or its shipment cancelled), or a carton's label was printed again to a new version (a reprint or an address
     * change). It is made again by printing it ({@link #printSet}); "Đã kiểm thùng" waits for that.
     */
    public boolean printSetStale() {
        PrintSet last = lastPrintSet();
        if (last == null) {
            return false;
        }
        if (cartons.stream().anyMatch(c -> c.status != PackageStatus.REMOVED && c.labelVersion == 0)) {
            return true;
        }
        Instant change = lastChange();
        return change != null && change.isAfter(last.printedAt());
    }

    /**
     * The print that made the current set: the first print at or after the last change to the session's cartons
     * ({@link #printSetStale()}). Null when the set was never printed or is out of date. The prints after it are the
     * same set printed again.
     */
    public PrintSet currentPrintSet() {
        if (printSets.isEmpty() || printSetStale()) {
            return null;
        }
        Instant change = lastChange();
        return printSets.stream().filter(p -> change == null || !p.printedAt().isBefore(change)).findFirst()
                .orElse(null);
    }

    /** The latest of: a live carton's current label version issued, a carton removed. Null when nothing happened. */
    private Instant lastChange() {
        Instant latest = null;
        for (Carton carton : cartons) {
            Instant at = carton.status == PackageStatus.REMOVED ? carton.removedAt : labelIssuedAt.get(carton.id);
            if (at != null && (latest == null || at.isAfter(latest))) {
                latest = at;
            }
        }
        return latest;
    }

    /** The print of the set made since the session was loaded, for the store to keep; null when none was. */
    public PrintSet printSetMade() { return printSetMade; }

    /** The cartons changed or added since the session was loaded, for the store to write. */
    public List<Carton> changedCartons() {
        return cartons.stream().filter(c -> changed.contains(c.id)).toList();
    }

    /** Whether the session's own state (status, who started or completed it) changed since it was loaded. */
    public boolean sessionChanged() { return sessionChanged; }

    /** The store wrote every change: the cartons are stored now, and nothing is pending. */
    public void saved() {
        cartons.forEach(carton -> carton.stored = true);
        changed.clear();
        prints.clear();
        printSetMade = null;
        sessionChanged = false;
    }

    public UUID sessionId() { return sessionId; }
    public String orderNumber() { return orderNumber; }
    public PackStatus status() { return status; }
    public Instant startedAt() { return startedAt; }
    public UUID startedBy() { return startedBy; }
    public Instant completedAt() { return completedAt; }
    public UUID completedBy() { return completedBy; }

    private Carton requireCarton(String lpn) {
        return carton(lpn).orElseThrow(() -> new BusinessException(ErrorCode.CARTON_NOT_IN_TASK, ("Carton %s was not "
                + "picked for order %s: ask the warehouse manager to check the picking and the stock")
                .formatted(lpn == null ? "" : lpn.trim(), orderNumber)));
    }

    private void requireOwner(UUID actor, boolean manager) {
        if (!manager && !Objects.equals(startedBy, actor)) {
            throw new BusinessException(ErrorCode.PACKING_TAKEN,
                    "Another worker is checking order %s; a warehouse manager may step in".formatted(orderNumber));
        }
    }

    private static BusinessException removed(Carton carton) {
        return new BusinessException(ErrorCode.PACK_STATE_CONFLICT, ("Carton %s was removed from the order (%s); it "
                + "waits in the put-back queue").formatted(carton.lpn, carton.removalReason));
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    // ------------------------------------------------------------------ the carton

    /** One shipping carton of the session (08 §5.2): a picked carton, from its scan to its shipment. */
    public static final class Carton {

        private final UUID id;
        private final int packageNo;
        private final String labelCode;
        private final UUID pickLineId;
        private final String lpn;
        private final UUID orderLineId;
        private final String sku;
        private final String lotNumber;
        private final int quantity;
        private boolean stored;
        private PackageStatus status;
        private Instant checkedAt;
        private UUID checkedBy;
        private Instant labeledAt;
        private UUID labeledBy;
        private int labelVersion;
        private Integer labelVerifiedVersion;
        private Instant labelVerifiedAt;
        private UUID labelVerifiedBy;
        private boolean legacyLabel;
        private Integer labelPrintedVersion;
        private Instant labelPrintedAt;
        private UUID labelPrintedBy;
        private BigDecimal lengthCm;
        private BigDecimal widthCm;
        private BigDecimal heightCm;
        private BigDecimal weightKg;
        private BigDecimal dimWeightKg;
        private boolean rotatable = true;
        private UUID shipmentId;
        private Instant removedAt;
        private UUID removedBy;
        private RemovalReason removalReason;
        private String removalNote;

        /** A carton new to the session, TO_CHECK. */
        Carton(UUID id, int packageNo, String labelCode, UUID pickLineId, String lpn, UUID orderLineId, String sku,
               String lotNumber, int quantity) {
            this.id = Objects.requireNonNull(id, "id");
            this.packageNo = packageNo;
            this.labelCode = Objects.requireNonNull(labelCode, "labelCode");
            this.pickLineId = Objects.requireNonNull(pickLineId, "pickLineId");
            this.lpn = Objects.requireNonNull(lpn, "lpn");
            this.orderLineId = Objects.requireNonNull(orderLineId, "orderLineId");
            this.sku = Objects.requireNonNull(sku, "sku");
            this.lotNumber = lotNumber;
            this.quantity = quantity;
            this.status = PackageStatus.TO_CHECK;
            this.stored = false;
        }

        /** Rehydration of a stored carton. */
        @SuppressWarnings("java:S107")
        public Carton(UUID id, int packageNo, String labelCode, PickedCarton picked, PackageStatus status,
                      Instant checkedAt, UUID checkedBy, Instant labeledAt, UUID labeledBy, int labelVersion,
                      BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm, BigDecimal weightKg,
                      BigDecimal dimWeightKg, boolean rotatable, UUID shipmentId, Instant removedAt, UUID removedBy,
                      RemovalReason removalReason, String removalNote) {
            this(id, packageNo, labelCode, picked, status, checkedAt, checkedBy, labeledAt, labeledBy, labelVersion,
                    null, null, null, false, lengthCm, widthCm, heightCm, weightKg, dimWeightKg, rotatable, shipmentId,
                    removedAt, removedBy, removalReason, removalNote);
        }

        /** Rehydration of a stored carton, with what the label's scan recorded (LC-IN-0212). */
        @SuppressWarnings("java:S107")
        public Carton(UUID id, int packageNo, String labelCode, PickedCarton picked, PackageStatus status,
                      Instant checkedAt, UUID checkedBy, Instant labeledAt, UUID labeledBy, int labelVersion,
                      Integer labelVerifiedVersion, Instant labelVerifiedAt, UUID labelVerifiedBy, boolean legacyLabel,
                      BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm, BigDecimal weightKg,
                      BigDecimal dimWeightKg, boolean rotatable, UUID shipmentId, Instant removedAt, UUID removedBy,
                      RemovalReason removalReason, String removalNote) {
            this(id, packageNo, labelCode, picked, status, checkedAt, checkedBy, labeledAt, labeledBy, labelVersion,
                    labelVerifiedVersion, labelVerifiedAt, labelVerifiedBy, legacyLabel, null, null, null, lengthCm,
                    widthCm, heightCm, weightKg, dimWeightKg, rotatable, shipmentId, removedAt, removedBy,
                    removalReason, removalNote);
        }

        /**
         * Rehydration of a stored carton, with what the label's scan recorded (LC-IN-0212) and which version of its
         * label was printed last (XUAT3-KT; null: never printed).
         */
        @SuppressWarnings("java:S107")
        public Carton(UUID id, int packageNo, String labelCode, PickedCarton picked, PackageStatus status,
                      Instant checkedAt, UUID checkedBy, Instant labeledAt, UUID labeledBy, int labelVersion,
                      Integer labelVerifiedVersion, Instant labelVerifiedAt, UUID labelVerifiedBy, boolean legacyLabel,
                      Integer labelPrintedVersion, Instant labelPrintedAt, UUID labelPrintedBy,
                      BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm, BigDecimal weightKg,
                      BigDecimal dimWeightKg, boolean rotatable, UUID shipmentId, Instant removedAt, UUID removedBy,
                      RemovalReason removalReason, String removalNote) {
            this.id = Objects.requireNonNull(id, "id");
            this.labelPrintedVersion = labelPrintedVersion;
            this.labelPrintedAt = labelPrintedAt;
            this.labelPrintedBy = labelPrintedBy;
            this.packageNo = packageNo;
            this.labelCode = Objects.requireNonNull(labelCode, "labelCode");
            this.labelVerifiedVersion = labelVerifiedVersion;
            this.labelVerifiedAt = labelVerifiedAt;
            this.labelVerifiedBy = labelVerifiedBy;
            this.legacyLabel = legacyLabel;
            this.pickLineId = picked.pickLineId();
            this.lpn = picked.lpn().toUpperCase(Locale.ROOT);
            this.orderLineId = picked.orderLineId();
            this.sku = picked.sku();
            this.lotNumber = picked.lotNumber();
            this.quantity = picked.quantity();
            this.status = Objects.requireNonNull(status, "status");
            if (status != PackageStatus.TO_CHECK && status != PackageStatus.CHECKED && status != PackageStatus.LABELED
                    && status != PackageStatus.REMOVED) {
                throw new IllegalArgumentException("A shipping carton is not " + status);
            }
            this.checkedAt = checkedAt;
            this.checkedBy = checkedBy;
            this.labeledAt = labeledAt;
            this.labeledBy = labeledBy;
            this.labelVersion = labelVersion;
            this.lengthCm = lengthCm;
            this.widthCm = widthCm;
            this.heightCm = heightCm;
            this.weightKg = weightKg;
            this.dimWeightKg = dimWeightKg;
            this.rotatable = rotatable;
            this.shipmentId = shipmentId;
            this.removedAt = removedAt;
            this.removedBy = removedBy;
            this.removalReason = removalReason;
            this.removalNote = removalNote;
            this.stored = true;
        }

        /** The carton spec's size and full weight, and the volumetric weight D × W × H / divisor (08 BR-07, BR-09). */
        private void measure(Spec spec, int divisor) {
            dimWeightKg = spec.dimWeightKg(divisor);
            lengthCm = spec.lengthCm();
            widthCm = spec.widthCm();
            heightCm = spec.heightCm();
            weightKg = spec.weightKg();
            rotatable = spec.rotatable();
        }

        private void removeFor(RemovalReason reason, String note, UUID actor, Instant now) {
            status = PackageStatus.REMOVED;
            removalReason = reason;
            removalNote = note == null || note.isBlank() ? null : note.trim();
            removedBy = actor;
            removedAt = Objects.requireNonNull(now, "now");
        }

        public UUID id() { return id; }
        public int packageNo() { return packageNo; }
        public String labelCode() { return labelCode; }
        public UUID pickLineId() { return pickLineId; }
        public String lpn() { return lpn; }
        public UUID orderLineId() { return orderLineId; }
        public String sku() { return sku; }
        public String lotNumber() { return lotNumber; }
        public int quantity() { return quantity; }
        /** Whether it is in the store (false: received in this session, not written yet). */
        public boolean stored() { return stored; }
        public PackageStatus status() { return status; }
        public Instant checkedAt() { return checkedAt; }
        public UUID checkedBy() { return checkedBy; }
        public Instant labeledAt() { return labeledAt; }
        public UUID labeledBy() { return labeledBy; }
        public int labelVersion() { return labelVersion; }
        public Integer labelVerifiedVersion() { return labelVerifiedVersion; }
        public Instant labelVerifiedAt() { return labelVerifiedAt; }
        public UUID labelVerifiedBy() { return labelVerifiedBy; }
        /** Labelled the old way, not handed over yet: its label is printed again before it is scanned or loaded. */
        public boolean legacyLabel() { return legacyLabel; }
        /** The barcode its label carries ({@code <label code>-V<version>}); null while it has no label. */
        public String labelBarcode() { return ShippingLabelCode.barcode(labelCode, labelVersion).orElse(null); }
        /** The label it has now was scanned against it (08 BR-08). */
        public boolean labelVerified() {
            return labelVersion > 0 && labelVerifiedVersion != null && labelVerifiedVersion == labelVersion;
        }
        /** The version of its label printed last; null when it was never printed (XUAT3-KT). */
        public Integer labelPrintedVersion() { return labelPrintedVersion; }
        public Instant labelPrintedAt() { return labelPrintedAt; }
        public UUID labelPrintedBy() { return labelPrintedBy; }
        /** The label it has now was printed: the check needs nothing more of it (08 BR-08). */
        public boolean labelPrinted() {
            return labelVersion > 0 && labelPrintedVersion != null && labelPrintedVersion == labelVersion;
        }
        /**
         * Its label must be printed (again) before the check is done: labelled the old way, or the current version of
         * its label - its first, one a reprint or an address change made, or a new carton's - was not printed. With no
         * {@link #labelPrintedAt()} it was never printed at all.
         */
        public boolean needsReprint() { return legacyLabel || labelVersion > 0 && !labelPrinted(); }
        public BigDecimal lengthCm() { return lengthCm; }
        public BigDecimal widthCm() { return widthCm; }
        public BigDecimal heightCm() { return heightCm; }
        public BigDecimal weightKg() { return weightKg; }
        public BigDecimal dimWeightKg() { return dimWeightKg; }
        public boolean rotatable() { return rotatable; }
        public UUID shipmentId() { return shipmentId; }
        public Instant removedAt() { return removedAt; }
        public UUID removedBy() { return removedBy; }
        public RemovalReason removalReason() { return removalReason; }
        public String removalNote() { return removalNote; }
    }
}
