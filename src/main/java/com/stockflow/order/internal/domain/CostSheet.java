package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.AggregateRoot;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What the Accountant knows a customer's SKU costs (ADR-0021; KE-HOACH 3.2, 3.4; BR-Q02 ... BR-Q04): 1 to 10 carton
 * breaks of a unit cost, a validity in Vietnam days, a note. It holds no percent (BR-Q14): the price band is worked out
 * when it is read, from the cost and the margin policy in force.
 *
 * <p>It never changes once saved (BR-Q03): a new cost is a new sheet, and the sheet in force is {@link #supersede
 * superseded} by it, so a quote priced on the old one still names the sheet it was priced on. At most one sheet per
 * SKU is ACTIVE (BR-Q04). Stated again in the database: {@code tg_sku_cost_sheet_immutable},
 * {@code tg_sku_cost_break_append_only}, {@code uk_sku_cost_sheet_active}, {@code tg_sku_cost_sheet_has_breaks},
 * {@code ck_sku_cost_sheet_validity}, {@code ck_sku_cost_sheet_window} and the primary key of the breaks.</p>
 *
 * <p>Reading the cost of a quantity ({@link #costAt}): the largest break at or below the cartons asked - between two
 * breaks the lower one, whose cost is the higher, the safe side; below the lowest break there is no cost
 * ({@link MissingCost#BELOW_LOWEST_BREAK}), never an extrapolation.</p>
 *
 * <p><b>A pricing request's sheet</b> (quote rework 18/12, D3; V20270421000300): since the rework the Accountant costs
 * one line of a {@link PricingRequest} on the route the coordinator locked, freight included - one unit cost, so the
 * sheet has exactly one break, at 1 carton ({@link #enterForRequest}), and names the request and the route version.
 * At most one sheet is ACTIVE per SKU <i>and request</i> ({@code uk_sku_cost_sheet_active_per_request}); the SKU-level
 * sheets of before (no request) count as one more "request" until they are CLOSED. A request with the same fingerprint
 * as an earlier one of the customer takes that one's sheet ({@link #reusedFor}, D13); an applied route change re-costs
 * a line ({@link #routeChanged}). {@code tg_sku_cost_sheet_request_line} states the rest at commit.</p>
 */
public final class CostSheet extends AggregateRoot {

    /** The most breaks a sheet has: {@code tg_sku_cost_sheet_has_breaks}. */
    public static final int MAX_BREAKS = 10;

    /**
     * Whether the sheet is in force; SUPERSEDED once a newer one is saved, for the record; CLOSED when it was taken out
     * of force with no newer one (the SKU-level sheets once every quote prices from a pricing request, D4).
     */
    public enum Status { ACTIVE, SUPERSEDED, CLOSED }

    /** How the sheet came to be ({@code ck_sku_cost_sheet_origin}). */
    public enum Origin {
        /** The Accountant typed it; its source is the sheet copied into the form, if any (T3). */
        ENTERED,
        /** "Extend the cost" (T1b): the same breaks and costs as the SKU's previous sheet, a new validity. */
        EXTENDED,
        /** A revision reusing the older SKU's plates (T2): the older SKU's sheet, copied; nobody typed it. */
        COPIED_FROM_PARENT,
        /** A pricing request with the fingerprint of an earlier one of the customer: that one's sheet, copied (D13). */
        REUSED,
        /** An applied route change re-costed the line: a new cost, superseding the request's sheet of the SKU. */
        ROUTE_CHANGE
    }

    /** The one break of a pricing request's sheet: a single unit cost prices every carton count. */
    public static final int REQUEST_BREAK = 1;

    /** Why a tier has no cost to measure its price against (KE-HOACH 3.4; the reasons of QUOTE_PRICING_NOT_READY). */
    public enum MissingCost { NO_COST, COST_EXPIRED, BELOW_LOWEST_BREAK }

    /** The cost a quantity reads: the break, or why there is none. Exactly one of the two is set. */
    public record CostReading(CostSheet sheet, CostBreak costBreak, MissingCost missing) {

        public boolean found() {
            return costBreak != null;
        }
    }

    /** What the Accountant typed for a new sheet. */
    public record Entry(UUID customerSkuId, String sku, UUID customerId, LocalDate validFrom, LocalDate validUntil,
                        List<CostBreak> breaks, UUID sourceSheetId, String note, UUID enteredBy, Instant enteredAt) {
    }

    private final UUID id;
    private final UUID customerSkuId;
    private final String sku;
    private final UUID customerId;
    private Status status;
    private final LocalDate validFrom;
    private final LocalDate validUntil;
    private final Origin origin;
    private final UUID sourceSheetId;
    private final UUID copiedForPlateSetId;
    private final UUID enteredBy;
    private final Instant enteredAt;
    private Instant supersededAt;
    private UUID supersededById;
    private final String note;
    private final List<CostBreak> breaks;
    private final UUID pricingRequestId;
    private final UUID pricingRouteId;
    private final Instant closedAt;
    private final long version;

    /** Rehydration of a stored SKU-level sheet (no pricing request). */
    public CostSheet(UUID id, UUID customerSkuId, String sku, UUID customerId, Status status, LocalDate validFrom,
                     LocalDate validUntil, Origin origin, UUID sourceSheetId, UUID copiedForPlateSetId,
                     UUID enteredBy, Instant enteredAt, Instant supersededAt, UUID supersededById, String note,
                     List<CostBreak> breaks, long version) {
        this(id, customerSkuId, sku, customerId, status, validFrom, validUntil, origin, sourceSheetId,
                copiedForPlateSetId, enteredBy, enteredAt, supersededAt, supersededById, note, breaks, null, null, null,
                version);
    }

    /** Rehydration of a stored sheet: every rule was checked when it was saved, the database holds it to them. */
    public CostSheet(UUID id, UUID customerSkuId, String sku, UUID customerId, Status status, LocalDate validFrom,
                     LocalDate validUntil, Origin origin, UUID sourceSheetId, UUID copiedForPlateSetId,
                     UUID enteredBy, Instant enteredAt, Instant supersededAt, UUID supersededById, String note,
                     List<CostBreak> breaks, UUID pricingRequestId, UUID pricingRouteId, Instant closedAt,
                     long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.customerSkuId = Objects.requireNonNull(customerSkuId, "customerSkuId");
        this.sku = Objects.requireNonNull(sku, "sku");
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.status = Objects.requireNonNull(status, "status");
        this.validFrom = Objects.requireNonNull(validFrom, "validFrom");
        this.validUntil = Objects.requireNonNull(validUntil, "validUntil");
        this.origin = Objects.requireNonNull(origin, "origin");
        this.sourceSheetId = sourceSheetId;
        this.copiedForPlateSetId = copiedForPlateSetId;
        this.enteredBy = enteredBy;
        this.enteredAt = Objects.requireNonNull(enteredAt, "enteredAt");
        this.supersededAt = supersededAt;
        this.supersededById = supersededById;
        this.note = note;
        this.breaks = sorted(breaks);
        this.pricingRequestId = pricingRequestId;
        this.pricingRouteId = pricingRouteId;
        this.closedAt = closedAt;
        this.version = version;
        if ((pricingRequestId == null) != (pricingRouteId == null)) {
            throw new IllegalArgumentException("a request's sheet names its route, and only a request's");
        }
    }

    /**
     * A sheet the Accountant typed (origin ENTERED), ACTIVE from the moment it is saved.
     *
     * @throws BusinessException {@code COST_SHEET_BREAKS_INVALID}: no break, more than {@value #MAX_BREAKS}, two at
     *         the same carton count (each break is checked by {@link CostBreak}); {@code COST_SHEET_VALIDITY_INVALID}:
     *         it ends before it starts, starts after the Vietnam day it is entered on (a sheet in force is read as
     *         ACTIVE and not past its last day, so one starting later would price quotes before it starts), or ends
     *         before that day (it would supersede the sheet in force and leave the SKU with no cost)
     */
    public static CostSheet enter(UUID id, Entry entry) {
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(entry.enteredBy(), "enteredBy");
        requireBreaks(entry.breaks());
        requireValidity(entry.validFrom(), entry.validUntil(), entry.enteredAt());
        String note = PricingRefusals.text(ErrorCode.VALIDATION_FAILED, "note", entry.note());
        return new CostSheet(id, entry.customerSkuId(), entry.sku(), entry.customerId(), Status.ACTIVE,
                entry.validFrom(), entry.validUntil(), Origin.ENTERED, entry.sourceSheetId(), null, entry.enteredBy(),
                entry.enteredAt(), null, null, note, entry.breaks(), 0);
    }

    /**
     * The cost of one line of pricing request {@code requestId}, costed on its route {@code routeId} (D3): what the
     * Accountant typed - one unit cost, freight included, so exactly one break, at {@value #REQUEST_BREAK} carton - as an
     * ENTERED sheet ({@link #enter}'s rules otherwise).
     *
     * @throws BusinessException {@code COST_SHEET_BREAKS_INVALID} for anything but one break at 1 carton, and as
     *         {@link #enter}
     */
    public static CostSheet enterForRequest(UUID id, Entry entry, UUID requestId, UUID routeId) {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(routeId, "routeId");
        CostSheet typed = enter(id, entry);
        typed.requireSingleBreak();
        return typed.ofRequest(id, Origin.ENTERED, typed.sourceSheetId, typed.enteredBy, typed.validFrom,
                typed.validUntil, typed.note, typed.breaks, requestId, routeId, typed.enteredAt);
    }

    /**
     * This sheet, an earlier request's sheet in force, taken by request {@code requestId} whose fingerprint is that
     * request's (D13): the same cost and last day, from the day of the reuse, origin REUSED, nobody's entry. The
     * fingerprint is the caller's to compare; {@code tg_sku_cost_sheet_origin} compares it again.
     *
     * @throws BusinessException {@code COST_SHEET_SUPERSEDED} for a sheet replaced; {@code COST_SHEET_VALIDITY_INVALID}
     *         for a sheet past its last day on the day of the reuse
     */
    public CostSheet reusedFor(UUID newId, UUID requestId, UUID routeId, Instant at) {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(routeId, "routeId");
        requireInForce();
        if (pricingRequestId == null || pricingRequestId.equals(requestId)) {
            throw new IllegalArgumentException("a sheet is reused from another pricing request's");
        }
        LocalDate day = BusinessCalendar.date(Objects.requireNonNull(at, "at"));
        requireValidity(day, validUntil, at);
        return ofRequest(newId, Origin.REUSED, id, null, day, validUntil, null, breaks, requestId, routeId, at);
    }

    /**
     * The cost an applied route change gives this request sheet's line (THIET-KE-BE §1.3): {@code unitCost} at 1 carton,
     * in force from the day the change was costed ({@code validFrom}) to {@code validUntil}, on the request's new route
     * version, origin ROUTE_CHANGE, its source this sheet - which the caller {@link #supersede}s with it.
     *
     * @throws BusinessException {@code COST_SHEET_SUPERSEDED} for a sheet replaced; as {@link #enter} for the validity
     */
    public CostSheet routeChanged(UUID newId, java.math.BigDecimal unitCost, LocalDate validFrom, LocalDate validUntil,
                                  UUID newRouteId, UUID by, Instant at) {
        Objects.requireNonNull(by, "by");
        Objects.requireNonNull(newRouteId, "newRouteId");
        if (pricingRequestId == null) {
            throw new IllegalArgumentException("only a pricing request's sheet is re-costed by a route change");
        }
        requireInForce();
        requireValidity(validFrom, validUntil, at);
        return ofRequest(newId, Origin.ROUTE_CHANGE, id, by, validFrom, validUntil, null,
                List.of(new CostBreak(REQUEST_BREAK, unitCost)), pricingRequestId, newRouteId, at);
    }

    private CostSheet ofRequest(UUID newId, Origin newOrigin, UUID source, UUID by, LocalDate from, LocalDate until,
                                String newNote, List<CostBreak> newBreaks, UUID requestId, UUID routeId, Instant at) {
        return new CostSheet(newId, customerSkuId, sku, customerId, Status.ACTIVE, from, until, newOrigin, source, null,
                by, at, null, null, newNote, newBreaks, requestId, routeId, null, 0);
    }

    private void requireSingleBreak() {
        if (breaks.size() != 1 || breaks.get(0).minCartons() != REQUEST_BREAK) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks",
                    "A pricing request's line has one unit cost, at " + REQUEST_BREAK + " carton");
        }
    }

    /**
     * "Extend the cost" (KE-HOACH 3.2c T1b; BR-Q36): a new sheet of this sheet's SKU with exactly its breaks and costs,
     * in force from {@code validFrom} (the day it is made) to {@code validUntil}, origin EXTENDED, its source this
     * sheet, entered by whoever clicked. An expired sheet may be extended; one already replaced may not - the newer
     * sheet is the one to extend. An extension never shortens (SOAT-CODE-5 F1): it supersedes this sheet, so one
     * ending on or before this sheet's last day would take validity away - or, ending the same day, change nothing but
     * the history. Stated again by {@code tg_sku_cost_sheet_origin} (same breaks, same SKU),
     * {@code tg_sku_cost_sheet_extension_later} and {@code ck_sku_cost_sheet_window}.
     *
     * @throws BusinessException {@code COST_SHEET_SUPERSEDED} when this sheet was replaced;
     *         {@code COST_SHEET_VALIDITY_INVALID} as {@link #enter}; {@code COST_SHEET_EXTENSION_NOT_LATER} when
     *         {@code validUntil} is not after this sheet's last day ({@code details.validUntil})
     */
    public CostSheet extend(UUID newId, LocalDate validFrom, LocalDate validUntil, UUID by, Instant at) {
        Objects.requireNonNull(by, "by");
        requireInForce();
        requireValidity(validFrom, validUntil, at);
        if (!validUntil.isAfter(this.validUntil)) {
            throw new BusinessException(ErrorCode.COST_SHEET_EXTENSION_NOT_LATER, "Cost sheet " + id + " runs until "
                    + this.validUntil + "; an extension to " + validUntil + " would not lengthen it", List.of(),
                    Map.<String, Object>of("validUntil", this.validUntil.toString()));
        }
        // An extension keeps the request (and its route) of the sheet it extends: tg_sku_cost_sheet_origin.
        return new CostSheet(newId, customerSkuId, sku, customerId, Status.ACTIVE, validFrom, validUntil,
                Origin.EXTENDED, id, null, by, at, null, null, null, breaks, pricingRequestId, pricingRouteId, null, 0);
    }

    /**
     * A revision reusing the older SKU's plates (KE-HOACH 3.2c T2; BR-Q37): this sheet, the parent SKU's sheet in
     * force, copied for the revision - its breaks and costs, its last day, from the day of the copy; origin
     * COPIED_FROM_PARENT, nobody's entry, naming the plate set the two SKUs share. Only a sheet that prices quotes on
     * the copy's day is copied ({@code tg_sku_cost_sheet_origin} reads the same); the SKU band is never copied.
     *
     * @param revisionSkuId the new SKU ({@code revisionSku} its code, {@code revisionCustomerId} its owner)
     * @throws BusinessException {@code COST_SHEET_SUPERSEDED} for a sheet replaced; {@code COST_SHEET_VALIDITY_INVALID}
     *         for a sheet past its last day on the copy's day
     */
    public CostSheet copiedFor(UUID newId, UUID revisionSkuId, String revisionSku, UUID revisionCustomerId,
                               UUID plateSetId, Instant at) {
        Objects.requireNonNull(plateSetId, "plateSetId");
        if (pricingRequestId != null) {
            throw new IllegalArgumentException("only a SKU-level sheet is copied to a revision (T2)");
        }
        requireInForce();
        LocalDate day = BusinessCalendar.date(Objects.requireNonNull(at, "at"));
        if (revisionSkuId.equals(customerSkuId)) {
            throw new IllegalArgumentException("a sheet is copied to another SKU");
        }
        requireValidity(day, validUntil, at);
        return new CostSheet(newId, revisionSkuId, revisionSku, revisionCustomerId, Status.ACTIVE, day, validUntil,
                Origin.COPIED_FROM_PARENT, id, plateSetId, null, at, null, null, null, breaks, 0);
    }

    private void requireInForce() {
        if (status != Status.ACTIVE) {
            throw new BusinessException(ErrorCode.COST_SHEET_SUPERSEDED, "Cost sheet " + id + " was already replaced",
                    List.of(), Map.<String, Object>of("activeSheetId", String.valueOf(supersededById)));
        }
    }

    /**
     * The last day of a sheet starting on {@code validFrom} when the Accountant gives none: {@code validFrom} plus the
     * policy's default validity (BR-Q02).
     */
    public static LocalDate defaultValidUntil(LocalDate validFrom, int validityDays) {
        return validFrom.plusDays(validityDays);
    }

    /**
     * This sheet replaced by {@code newer}, a sheet of the same SKU saved now.
     *
     * @throws BusinessException {@code COST_SHEET_SUPERSEDED} when it was replaced already
     */
    public void supersede(CostSheet newer, Instant at) {
        if (status != Status.ACTIVE) {
            throw new BusinessException(ErrorCode.COST_SHEET_SUPERSEDED, "Cost sheet " + id + " was already replaced",
                    List.of(), Map.<String, Object>of("activeSheetId", String.valueOf(supersededById)));
        }
        if (!newer.customerSkuId.equals(customerSkuId) || newer.id.equals(id)
                || !Objects.equals(newer.pricingRequestId, pricingRequestId)) {
            throw new IllegalArgumentException("a sheet is superseded by another sheet of the same SKU and request");
        }
        status = Status.SUPERSEDED;
        supersededAt = Objects.requireNonNull(at, "at");
        supersededById = newer.id;
    }

    /**
     * The break a tier of {@code cartons} cartons reads: the largest at or below it; empty below the lowest.
     */
    public Optional<CostBreak> costAt(int cartons) {
        CostBreak found = null;
        for (CostBreak b : breaks) {
            if (b.minCartons() <= cartons) {
                found = b;
            }
        }
        return Optional.ofNullable(found);
    }

    /**
     * Whether the sheet prices a quote on {@code day} (a Vietnam day): ACTIVE and not past its last day - the rule of
     * {@code ordering.cost_sheet_valid}.
     */
    public boolean isValidOn(LocalDate day) {
        return status == Status.ACTIVE && !validUntil.isBefore(day);
    }

    /**
     * The cost {@code cartons} cartons read on {@code day} from the SKU's sheet in force, {@code sheet} (empty: the SKU
     * has none): {@code NO_COST} without a sheet, {@code COST_EXPIRED} past its last day, {@code BELOW_LOWEST_BREAK}
     * under its lowest break.
     */
    public static CostReading read(Optional<CostSheet> sheet, int cartons, LocalDate day) {
        if (sheet.isEmpty() || sheet.get().status != Status.ACTIVE) {
            return new CostReading(null, null, MissingCost.NO_COST);
        }
        CostSheet found = sheet.get();
        if (!found.isValidOn(day)) {
            return new CostReading(found, null, MissingCost.COST_EXPIRED);
        }
        return found.costAt(cartons).map(b -> new CostReading(found, b, null))
                .orElseGet(() -> new CostReading(found, null, MissingCost.BELOW_LOWEST_BREAK));
    }

    /** Whether {@code minCartons} is one of the sheet's breaks (a pair per break names a real break, BR-Q06). */
    public boolean hasBreakAt(int minCartons) {
        return breaks.stream().anyMatch(b -> b.minCartons() == minCartons);
    }

    private static void requireBreaks(List<CostBreak> breaks) {
        if (breaks == null || breaks.isEmpty()) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks", "A cost sheet has a break");
        }
        if (breaks.size() > MAX_BREAKS) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks",
                    "A cost sheet has at most " + MAX_BREAKS + " breaks");
        }
        if (breaks.stream().map(CostBreak::minCartons).distinct().count() != breaks.size()) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_BREAKS_INVALID, "breaks.minCartons",
                    "Two breaks start at the same carton count");
        }
    }

    private static void requireValidity(LocalDate validFrom, LocalDate validUntil, Instant enteredAt) {
        if (validFrom == null || validUntil == null) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_VALIDITY_INVALID, validFrom == null ? "validFrom"
                    : "validUntil", "A cost sheet has a first and a last day");
        }
        if (validUntil.isBefore(validFrom)) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_VALIDITY_INVALID, "validUntil",
                    "A cost sheet ends on or after the day it starts");
        }
        LocalDate enteredOn = BusinessCalendar.date(enteredAt);
        if (validFrom.isAfter(enteredOn)) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_VALIDITY_INVALID, "validFrom",
                    "A cost sheet starts on or before the day it is entered");
        }
        // A sheet takes over from the one in force the moment it is saved: one already ended would leave the SKU with
        // no cost (COST_EXPIRED) and every quote line of it without a band (SOAT-CODE-1 F2).
        if (validUntil.isBefore(enteredOn)) {
            throw PricingRefusals.refused(ErrorCode.COST_SHEET_VALIDITY_INVALID, "validUntil",
                    "A cost sheet ends on or after the day it is entered");
        }
    }

    private static List<CostBreak> sorted(List<CostBreak> breaks) {
        List<CostBreak> copy = new ArrayList<>(Objects.requireNonNull(breaks, "breaks"));
        copy.sort(Comparator.comparingInt(CostBreak::minCartons));
        return List.copyOf(copy);
    }

    public UUID id() { return id; }
    public UUID customerSkuId() { return customerSkuId; }
    public String sku() { return sku; }
    public UUID customerId() { return customerId; }
    public Status status() { return status; }
    public LocalDate validFrom() { return validFrom; }
    public LocalDate validUntil() { return validUntil; }
    public Origin origin() { return origin; }
    public UUID sourceSheetId() { return sourceSheetId; }
    /** COPIED_FROM_PARENT only: the plate set the SKU shares with its parent SKU. */
    public UUID copiedForPlateSetId() { return copiedForPlateSetId; }
    public UUID enteredBy() { return enteredBy; }
    public Instant enteredAt() { return enteredAt; }
    public Instant supersededAt() { return supersededAt; }
    public UUID supersededById() { return supersededById; }
    public String note() { return note; }
    /** The pricing request whose line it costs; null for a SKU-level sheet. */
    public UUID pricingRequestId() { return pricingRequestId; }
    /** The route version of the request it was costed on; null for a SKU-level sheet. */
    public UUID pricingRouteId() { return pricingRouteId; }
    /** When it was CLOSED; null otherwise. */
    public Instant closedAt() { return closedAt; }
    /** By carton count, lowest first. */
    public List<CostBreak> breaks() { return breaks; }
    public long version() { return version; }
}
