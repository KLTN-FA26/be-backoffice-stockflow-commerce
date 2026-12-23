package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.api.FieldError;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A set of printing plates of one or more customer SKUs (KE-HOACH 3.11.3; LUONG-NGHIEP-VU 4.2; THIET-KE c.12), kept by
 * the Production Coordinator: how many plates, why they were made and, once the first production order printing with
 * it went into production, the workshop keeping it. What making it costs (for a PER_RUN method, what every run's plates
 * cost) is not the coordinator's to say: it is the Sales Manager's price of one plate times the plates made
 * ({@link PlatePrice}; owner decision 23/12/2026), read when the set is born, and nothing while the list has no price.
 *
 * <pre>
 *   NOT_MADE ──made──▶ IN_USE ──retired──▶ RETIRED
 *      └─────────────retired────────────────▲
 * </pre>
 *
 * <p>EXPIRED is not a state: {@link #expired} works it out from the day, the pieces printed ({@link PlateUsage}) and
 * the method's limits as they are now ({@link PlateLimits}), plus what the coordinator extended. A stored state would
 * lag behind the clock until a job ran; nothing in the database depends on the clock.</p>
 *
 * <p>Immutable: every move returns the set as it is afterwards, and the service writes it with its history row.
 * Stated again in the database ({@code V20270420000800}): the CHECKs of {@code ordering.plate_set},
 * {@code tg_plate_set_insert}, {@code tg_plate_set_transition}, {@code tg_plate_set_change_recorded}.</p>
 *
 * @param perRun        plates made for every run: IN_USE from birth, kept by nobody, never expiring
 * @param cost          whole dong, above 0; null while the price list has no price for it, and for a backfilled set
 *                      nobody entered a cost for - "no cost", never read as 0 (SOAT-CODE-8 #3; {@code ck_plate_set_cost})
 * @param unitPrice     the listed price of one plate that made {@code cost}: {@code cost = unitPrice x plateCount}. Null
 *                      when the cost did not come from the list - none yet, or corrected by hand
 *                      ({@code ck_plate_set_unit_price})
 * @param companyBorne  never charged to a customer (a workshop's or a change of workshop's remake)
 * @param feeOrderId    the order carrying this making's plate fee (B2.5); null while none does
 * @param feeState      who pays for this making ({@link PlateFeeState}): CARRIED exactly while {@code feeOrderId}
 *                      names an order, BORNE exactly when {@code companyBorne}; {@link #feeOwed} is the one reading of
 *                      "a making the customer still owes" ({@code ck_plate_set_fee_state})
 * @param basedOnSetId  the set a remake replaces; null unless a remake (SOAT-CODE-9 #2: one fact per column)
 * @param baseSetId     the set whose other plates this one prints with: a PARTIAL set's base, kept by every set made
 *                      from it (a remake, new plates at another workshop) - a "partial" set ({@link #partial}); null for
 *                      a whole set, a full set included
 * @param extendedUnits pieces added to the method's life by "Vẫn dùng được"
 * @param enteredBy     who drew it up; null only for a backfilled set
 */
@SuppressWarnings("java:S107") // one component per column of ordering.plate_set
public record PlateSet(UUID id, String methodCode, boolean perRun, int plateCount, BigDecimal cost,
                       BigDecimal unitPrice, PlateSetCause cause, boolean companyBorne, UUID feeOrderId, PlateFeeState feeState,
                       UUID originSnapshotId,
                       UUID basedOnSetId, UUID baseSetId, PlateSetStatus status, UUID holderWorkshopId, LocalDate madeOn,
                       LocalDate extendedUntil, Long extendedUnits, PlateRetiredKind retiredKind,
                       String retiredReason, UUID retiredBy, Instant retiredAt, String note, UUID enteredBy,
                       Instant enteredAt, long version) {

    /** {@code ck_plate_set_plate_count}. */
    public static final int MAX_PLATES = 99;

    /** The longest reason or note ({@code varchar(500)}). */
    public static final int MAX_TEXT = 500;

    /** {@code numeric(19,0)}: the largest cost the column holds. */
    private static final BigDecimal MAX_COST = new BigDecimal("9999999999999999999");

    public PlateSet {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(methodCode, "methodCode");
        Objects.requireNonNull(cause, "cause");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(feeState, "feeState");
        // The CHECKs of ordering.plate_set, so a row that breaks one fails on load rather than in a decision.
        if (cost != null && cost.signum() <= 0) {
            throw new IllegalStateException("Plate set " + id + ": no cost is null, never 0");
        }
        if (unitPrice != null && (unitPrice.signum() <= 0 || cost == null
                || cost.compareTo(unitPrice.multiply(BigDecimal.valueOf(plateCount))) != 0)) {
            throw new IllegalStateException("Plate set " + id + ": " + plateCount + " plates at " + unitPrice
                    + " do not cost " + cost);
        }
        if (perRun && (holderWorkshopId != null || madeOn != null || status == PlateSetStatus.NOT_MADE
                || extendedUntil != null || extendedUnits != null || cause.remake())) {
            throw new IllegalStateException("Plate set " + id + ": a set made for every run is in use, kept by nobody");
        }
        if (!perRun && (holderWorkshopId == null) != (madeOn == null)) {
            throw new IllegalStateException("Plate set " + id + ": a kept set has a keeper exactly once it is made");
        }
        if ((status == PlateSetStatus.RETIRED) != (retiredKind != null)) {
            throw new IllegalStateException("Plate set " + id + ": a retired set says why, and only a retired set");
        }
        if ((basedOnSetId != null) != cause.remake()) {
            throw new IllegalStateException("Plate set " + id + ": a remake, and only a remake, names the set it replaces");
        }
        if ((cause == PlateSetCause.PARTIAL && baseSetId == null)
                || (baseSetId != null && cause != PlateSetCause.PARTIAL && !cause.remake())
                || id.equals(baseSetId) || id.equals(basedOnSetId)) {
            throw new IllegalStateException("Plate set " + id + ": a PARTIAL set, or a set made from one, names its base");
        }
        // ck_plate_set_fee_state: the fee follows its carrier and its payer, never the other way round.
        if ((feeState == PlateFeeState.CARRIED) != (feeOrderId != null)
                || (feeState == PlateFeeState.BORNE) != companyBorne
                || (perRun && feeState != PlateFeeState.NONE && feeState != PlateFeeState.BORNE)
                || (feeState == PlateFeeState.NONE && !perRun && status == PlateSetStatus.NOT_MADE)) {
            throw new IllegalStateException("Plate set " + id + ": fee " + feeState + " with fee order " + feeOrderId
                    + (companyBorne ? ", the company's" : "") + (perRun ? ", made for every run" : "") + ", " + status);
        }
    }

    /**
     * A new set, born of a design's approval or of a remake: NOT_MADE, or IN_USE when made for every run. It costs
     * {@code unitPrice} times its plates; with no price, or no plate, it is born with no cost and nothing is refused -
     * the plates are decided now, the money when the Sales Manager lists the price ({@link #priced}).
     *
     * @param unitPrice the listed price of one plate; null when the list has none for this set
     * @throws BusinessException {@code PLATE_SET_INVALID} for {@code plateCount} outside 0-99
     */
    @SuppressWarnings("java:S107") // one argument per fact of a new set
    public static PlateSet born(UUID id, String methodCode, boolean perRun, int plateCount, BigDecimal unitPrice,
                                PlateSetCause cause, boolean companyBorne, UUID originSnapshotId, UUID builtOn,
                                UUID by, Instant at) {
        // The one set it names: a PARTIAL set's base, a remake's replaced set (a remake of a whole set has no base).
        return born(id, methodCode, perRun, plateCount, unitPrice, cause, companyBorne, originSnapshotId,
                cause.remake() ? builtOn : null, cause == PlateSetCause.PARTIAL ? builtOn : null, by, at);
    }

    /**
     * A new set, naming both facts (SOAT-CODE-9 #2): {@code basedOnSetId} the set a remake replaces,
     * {@code baseSetId} the base whose other plates it prints with - a PARTIAL set's, or the one a set made from a
     * PARTIAL set keeps.
     */
    @SuppressWarnings("java:S107") // one argument per fact of a new set
    public static PlateSet born(UUID id, String methodCode, boolean perRun, int plateCount, BigDecimal unitPrice,
                                PlateSetCause cause, boolean companyBorne, UUID originSnapshotId, UUID basedOnSetId,
                                UUID baseSetId, UUID by, Instant at) {
        if (cause == PlateSetCause.BACKFILL) {
            throw new IllegalArgumentException("Only V20270420000800 backfills a set");
        }
        if (perRun != (cause == PlateSetCause.PER_RUN)) {
            throw new IllegalArgumentException("A set made for every run is born of a PER_RUN method, and only it");
        }
        if (plateCount < 0 || plateCount > MAX_PLATES) {
            throw invalid("plateCount", "Range", "A plate set has 0 to 99 plates");
        }
        boolean borne = companyBorne || cause.alwaysCompanyBorne();
        // C5: a customer's making is owed from the moment it is decided; plates made for every run are charged per run.
        PlateFeeState fee = borne ? PlateFeeState.BORNE : perRun ? PlateFeeState.NONE : PlateFeeState.OWED;
        BigDecimal listed = plateCount == 0 ? null : unitPrice;
        return new PlateSet(id, methodCode, perRun, plateCount, PlatePrice.amount(listed, plateCount), listed, cause,
                borne, null, fee,
                originSnapshotId, basedOnSetId, baseSetId,
                perRun ? PlateSetStatus.IN_USE : PlateSetStatus.NOT_MADE, null, null, null, null, null, null, null,
                null, null, Objects.requireNonNull(by, "by"), at, 0);
    }

    /**
     * Made: the first production order printing with it went into production at {@code workshopId} on {@code day}
     * (a Vietnam day). That workshop keeps it.
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID} unless NOT_MADE
     */
    public PlateSet made(UUID workshopId, LocalDate day) {
        requireStatus(PlateSetStatus.NOT_MADE, "made");
        return with(PlateSetStatus.IN_USE, Objects.requireNonNull(workshopId, "workshopId"),
                Objects.requireNonNull(day, "day"), extendedUntil, extendedUnits, null, null, null, null);
    }

    /**
     * "Chuyển khuôn sang": another workshop keeps the set from now on (free).
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID} unless a kept set IN_USE kept by another workshop
     */
    public PlateSet transferredTo(UUID workshopId) {
        requireKeptInUse("transferred");
        if (Objects.equals(workshopId, holderWorkshopId)) {
            throw state("transferred to the workshop keeping it already");
        }
        return with(status, Objects.requireNonNull(workshopId, "workshopId"), madeOn, extendedUntil,
                extendedUnits, null, null, null, null);
    }

    /**
     * Retired, for good. A reason the coordinator chooses needs the reason and who.
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID} when retired already; {@code PLATE_SET_INVALID}
     *         (field {@code reason}) for a coordinator's kind with no reason
     */
    public PlateSet retired(PlateRetiredKind kind, String reason, UUID by, Instant at) {
        if (status == PlateSetStatus.RETIRED) {
            throw state("retired again");
        }
        Objects.requireNonNull(kind, "kind");
        String why = reason == null || reason.isBlank() ? null : reason.strip();
        if (kind.byPerson() && (why == null || by == null)) {
            throw invalid("reason", "NotBlank", "Say why the plate set is retired");
        }
        if (why != null && why.length() > MAX_TEXT) {
            throw invalid("reason", "Size", "The reason is at most 500 characters");
        }
        return with(PlateSetStatus.RETIRED, holderWorkshopId, madeOn, extendedUntil, extendedUnits, kind,
                why, by, Objects.requireNonNull(at, "at"));
    }

    /**
     * "Vẫn dùng được": the coordinator says the set is still good - kept at least until {@code until}, and/or good for
     * {@code units} more pieces than the method's life. Allowed on any kept set in use, expired or not, so a reminder
     * of an approaching keep-until day can be answered before it passes.
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID} unless a kept set IN_USE; {@code PLATE_SET_INVALID}
     *         when neither is given, {@code until} is not after {@code today}, or {@code units} is below 1
     */
    public PlateSet extended(LocalDate until, Long units, LocalDate today) {
        requireKeptInUse("extended");
        if (until == null && units == null) {
            throw invalid("until", "NotNull", "Give the day the plates are kept until, or the pieces they still print");
        }
        if (until != null && !until.isAfter(today)) {
            throw invalid("until", "Future", "The plates are kept until a day after today");
        }
        if (units != null && units < 1) {
            throw invalid("units", "Min", "The plates print at least 1 more piece");
        }
        LocalDate keptUntil = until == null ? extendedUntil : until;
        Long moreUnits = extendedUnits;
        if (units != null) {
            moreUnits = Math.addExact(extendedUnits == null ? 0L : extendedUnits.longValue(), units.longValue());
        }
        return with(status, holderWorkshopId, madeOn, keptUntil, moreUnits, null, null, null, null);
    }

    /**
     * Prints with {@code remade} from now on: the base this PARTIAL set completes was retired and {@code remade} makes
     * it again (owner decision D3). Its own plates, status and keeper do not change. Stated again by
     * {@code tg_plate_set_base_adopted}.
     *
     * @throws IllegalStateException unless this is a live PARTIAL set and {@code remade} is a remake (not new plates at
     *         another workshop, which leave the base live) of this set's base
     */
    public PlateSet baseAdopted(PlateSet remade) {
        if (!partial() || status == PlateSetStatus.RETIRED) {
            throw new IllegalStateException("Plate set " + id + " is not a live set built on a base");
        }
        if (!remade.cause().remake() || remade.cause() == PlateSetCause.REMAKE_PRODUCER
                || !Objects.equals(remade.basedOnSetId(), baseSetId)) {
            throw new IllegalStateException("Plate set " + remade.id() + " does not make base " + baseSetId
                    + " again");
        }
        return new PlateSet(id, methodCode, perRun, plateCount, cost, unitPrice, cause, companyBorne, feeOrderId, feeState,
                originSnapshotId, basedOnSetId, remade.id(), status, holderWorkshopId, madeOn, extendedUntil, extendedUnits,
                retiredKind, retiredReason, retiredBy, retiredAt, note, enteredBy, enteredAt, version);
    }

    /**
     * The cost corrected by hand, by the Sales Manager: only before the plates are made, or for a set made for every run
     * (the next runs' cost). A corrected set leaves the price list ({@code unitPrice} null): a price saved later no
     * longer moves it, or the correction would be undone by a change made for other plates.
     *
     * <p>A set with no cost (null) is given its first one the same way, made or not (SOAT-CODE-8 #3).</p>
     *
     * @throws BusinessException {@code PLATE_SET_STATE_INVALID} otherwise; {@code PLATE_SET_INVALID} (field
     *         {@code cost}) for a cost not whole, not above 0, or unchanged
     */
    public PlateSet costCorrected(BigDecimal newCost) {
        if (!(status == PlateSetStatus.NOT_MADE || (perRun && status == PlateSetStatus.IN_USE)
              || (cost == null && status == PlateSetStatus.IN_USE))) {
            throw state("given another cost once made");
        }
        BigDecimal checked = requireCost(newCost);
        if (cost != null && checked.compareTo(cost) == 0) {
            throw invalid("cost", "Changed", "The cost is already " + cost.toPlainString());
        }
        return withCost(checked, null);
    }

    /**
     * Waiting for the Sales Manager's price: plates to pay for, no cost yet. Whoever bears them and whether or not they
     * are made already - a company-borne set is printed with before its price is known, and the borne report needs the
     * figure all the same.
     */
    public boolean waitsForPrice() {
        return live() && cost == null && plateCount > 0;
    }

    /**
     * Whether a changed price still moves this set: its cost came from the list and nobody pays it yet - not made and
     * owed, or made for every run (the next runs' cost). A set an order carries, one the company bears and one made
     * already keep the price they were born with, or money already agreed or booked would change behind it.
     */
    public boolean followsPriceList() {
        return unitPrice != null && ((status == PlateSetStatus.NOT_MADE && feeState == PlateFeeState.OWED)
                || (perRun && status == PlateSetStatus.IN_USE && feeState == PlateFeeState.NONE));
    }

    /**
     * The set at the listed {@code price} of one plate: the first cost of a set that waited, or the new one of a set
     * nobody pays yet.
     *
     * @throws IllegalStateException unless the set {@linkplain #waitsForPrice() waits} for a price or
     *                               {@linkplain #followsPriceList() follows} the list
     */
    public PlateSet priced(BigDecimal price) {
        if (!waitsForPrice() && !followsPriceList()) {
            throw new IllegalStateException("Plate set " + id + " takes no price from the list");
        }
        Objects.requireNonNull(price, "price");
        return withCost(PlatePrice.amount(price, plateCount), price);
    }

    /**
     * B2.5: order {@code orderId} carries this making's plate fee - recorded when the quote charging it becomes that
     * order, once ({@code tg_plate_set_fee_order}). Never on a set made for every run (each run is charged, nothing is
     * recorded), on one the company bears ({@code ck_plate_set_fee_order}), nor on a retired one (SOAT-CODE-8 #5). A
     * set made already that no order carries may still be carried by the order of a quote that charged it while it was
     * not made: that order pays for the making once (SOAT-CODE-8 #1). OWED becomes CARRIED (C5); a set made before the
     * rule (NONE) owes nothing to carry.
     *
     * @throws BusinessException {@code QUOTE_PLATE_FEE_REORDER} when another order carries it already
     */
    public PlateSet feeRecorded(UUID orderId) {
        Objects.requireNonNull(orderId, "orderId");
        if (perRun || companyBorne || feeState == PlateFeeState.NONE) {
            throw new IllegalStateException("Plate set " + id + ": a fee is recorded only on a kept set the customer "
                    + "pays for");
        }
        if (status == PlateSetStatus.RETIRED) {
            // SOAT-CODE-8 #5: a retired set is never made (again); its remake carries the fee ({@code tg_plate_set_transition}).
            throw new IllegalStateException("Plate set " + id + ": a retired set carries no new plate fee");
        }
        if (orderId.equals(feeOrderId)) {
            return this;
        }
        if (feeOrderId != null) {
            throw new BusinessException(ErrorCode.QUOTE_PLATE_FEE_REORDER, "Plate set " + id + ": order " + feeOrderId
                    + " carries the fee of this making already", List.of(),
                    Map.of("plateSetId", id, "feeOrderId", feeOrderId));
        }
        return withFee(orderId, PlateFeeState.CARRIED);
    }

    /**
     * B2.5: the order carrying the fee no longer pays for this making while it is not made - cancelled, or, still a
     * draft, a supplement took off every SKU of it printing with the set (QUYET-DINH-16-12 C6, SOAT-CODE-13 N1) - so
     * the next quote of its SKU carries the fee again ({@code tg_plate_set_fee_order} allows it only then; once the
     * plates exist, the order owes them for good). CARRIED becomes OWED (C5).
     *
     * @throws IllegalStateException unless the set is NOT_MADE with a fee order
     */
    public PlateSet feeReleased() {
        if (feeState != PlateFeeState.CARRIED || status != PlateSetStatus.NOT_MADE) {
            throw new IllegalStateException("Plate set " + id + ": only a set not made yet gives its fee back");
        }
        return withFee(null, PlateFeeState.OWED);
    }

    /**
     * SOAT-CODE-13 N2: this set, retired before it was ever made, was made again as {@code successor}, which carries
     * the same order now - the customer pays once for one making, so this set carries nothing any more
     * ({@code tg_plate_set_fee_order}: a retired set never made gives its fee only to the set made in its place).
     *
     * @throws IllegalStateException unless this set is retired, never made, with a fee order, and {@code successor}
     *                               was made in its place and carries that order
     */
    public PlateSet feeHandedOver(PlateSet successor) {
        Objects.requireNonNull(successor, "successor");
        if (feeState != PlateFeeState.CARRIED || status != PlateSetStatus.RETIRED || madeOn != null
                || !id.equals(successor.basedOnSetId()) || !feeOrderId.equals(successor.feeOrderId())) {
            throw new IllegalStateException("Plate set " + id + ": only a retired set never made hands its fee to the "
                    + "set made in its place, carrying the same order");
        }
        return withFee(null, PlateFeeState.OWED);
    }

    /**
     * SOAT-CODE-15 P1: what the company bears of each of {@code made} - the made sets a cancelled order carried - once
     * the cancellation fee {@code feeKept} (what the customer is charged, no VAT in it; 0 with no settlement) has paid
     * for what it can: the fee covers the sets largest cost first (then by id), each in full before the next, so as few
     * sets as possible are left part-paid. A set the fee covers in full is missing from the result: its order stays the
     * carrier. Read once, at the cancellation: a later change of the settlement does not rewrite it.
     *
     * @return the amount above 0 the company bears, by set, in the order the fee was spread
     */
    public static Map<UUID, BigDecimal> uncoveredByCancellationFee(List<PlateSet> made, BigDecimal feeKept) {
        BigDecimal left = feeKept == null || feeKept.signum() < 0 ? BigDecimal.ZERO : feeKept;
        Map<UUID, BigDecimal> borne = new LinkedHashMap<>();
        List<PlateSet> largestFirst = made.stream()
                .sorted(java.util.Comparator.comparing((PlateSet s) -> s.cost() == null ? BigDecimal.ZERO : s.cost())
                        .reversed().thenComparing(PlateSet::id))
                .toList();
        for (PlateSet set : largestFirst) {
            BigDecimal cost = set.cost() == null ? BigDecimal.ZERO : set.cost();
            BigDecimal covered = cost.min(left);
            left = left.subtract(covered);
            if (cost.compareTo(covered) > 0) {
                borne.put(set.id(), cost.subtract(covered));
            }
        }
        return borne;
    }

    /**
     * SOAT-CODE-14 M3, SOAT-CODE-15 P1: the order carrying this making was cancelled after the plates were made, and
     * its cancellation fee did not cover them - the rest of the plate fee went back with the money - so the company
     * bears {@code amount} of the making ({@link #uncoveredByCancellationFee}) from now on (BORNE, shown in the borne
     * report and the margin report as {@code CARRIER_CANCELLED_AFTER_MADE}, dated by the cancellation), and the plates
     * stay usable with no fee for the next order. The order, amount and moment are recorded on the row
     * ({@code borne_after_order_id}, {@code borne_amount}, {@code borne_at}); {@code tg_plate_set_transition} allows
     * this move only then, {@code ck_plate_set_borne_reason} keeps the amount above 0 and at most the cost.
     *
     * @throws IllegalStateException unless the set is made and carried by an order, and {@code amount} above 0 and at
     *                               most its cost
     */
    public PlateSet borneAfterCancellation(BigDecimal amount) {
        if (feeState != PlateFeeState.CARRIED || madeOn == null) {
            throw new IllegalStateException("Plate set " + id + ": only a made set carried by an order is borne after "
                    + "its cancellation");
        }
        if (amount == null || amount.signum() <= 0 || cost == null || amount.compareTo(cost) > 0) {
            throw new IllegalStateException("Plate set " + id + ": the company bears above 0 and at most what the "
                    + "plates cost, not " + amount);
        }
        return new PlateSet(id, methodCode, perRun, plateCount, cost, unitPrice, cause, true, null, PlateFeeState.BORNE,
                originSnapshotId, basedOnSetId, baseSetId, status, holderWorkshopId, madeOn, extendedUntil,
                extendedUnits, retiredKind, retiredReason, retiredBy, retiredAt, note, enteredBy, enteredAt, version);
    }

    /**
     * QUYET-DINH-16-12 C5: the customer still owes this making - no live order carries it, the company does not bear it,
     * it is not made for every run. The one reading of it ({@link PlateFeeRule}, the prefill, the borne report, the
     * notice); its SQL twin is {@code fee_state = 'OWED'} ({@code ordering.check_quote_plate_charges},
     * {@code PlateUsageQuery.borne}).
     */
    public boolean feeOwed() {
        return feeState == PlateFeeState.OWED;
    }

    private PlateSet withFee(UUID orderId, PlateFeeState state) {
        return new PlateSet(id, methodCode, perRun, plateCount, cost, unitPrice, cause, companyBorne, orderId, state,
                originSnapshotId, basedOnSetId, baseSetId, status, holderWorkshopId, madeOn, extendedUntil, extendedUnits, retiredKind,
                retiredReason, retiredBy, retiredAt, note, enteredBy, enteredAt, version);
    }

    /**
     * The last day the set is kept, from the later of its last production (or the day it was made) plus the method's
     * idle months, and the day the coordinator extended it to. Null when nothing limits it by days: a set made for
     * every run, one not made yet, or a method without an idle limit.
     */
    public LocalDate keepUntil(PlateLimits limits, PlateUsage usage) {
        if (perRun || limits.idleMonths() == null || status == PlateSetStatus.NOT_MADE) {
            return null;
        }
        LocalDate from = usage.lastUsedOn() != null ? usage.lastUsedOn() : madeOn;
        if (from == null) {
            return extendedUntil;
        }
        LocalDate byIdle = from.plusMonths(limits.idleMonths());
        return extendedUntil != null && extendedUntil.isAfter(byIdle) ? extendedUntil : byIdle;
    }

    /** Whether the set printed as many pieces as its method's life plus what was extended. */
    public boolean wornByUse(PlateLimits limits, PlateUsage usage) {
        if (perRun || limits.lifeUnits() == null) {
            return false;
        }
        long life = limits.lifeUnits() + (extendedUnits == null ? 0 : extendedUnits);
        return usage.unitsPrinted() >= life;
    }

    /** EXPIRED, worked out now: a kept set in use past its keep-until day, or printed past its life. */
    public boolean expired(PlateLimits limits, PlateUsage usage, LocalDate today) {
        if (perRun || status != PlateSetStatus.IN_USE) {
            return false;
        }
        LocalDate keep = keepUntil(limits, usage);
        return (keep != null && keep.isBefore(today)) || wornByUse(limits, usage);
    }

    /** Whether a production order may print with it as it is: not retired, not expired. */
    public boolean usable(PlateLimits limits, PlateUsage usage, LocalDate today) {
        return status != PlateSetStatus.RETIRED && !expired(limits, usage, today);
    }

    public boolean live() {
        return status != PlateSetStatus.RETIRED;
    }

    /**
     * Prints with the other plates of a base ({@link #baseSetId}): a PARTIAL set, or a set made from one - its remake,
     * new plates at another workshop - which completes the same base (SOAT-CODE-9 #2).
     */
    public boolean partial() {
        return baseSetId != null;
    }

    /** Whether what making it costs is known (SOAT-CODE-8 #3); false while the price list has no price for it. */
    public boolean costEntered() {
        return cost != null;
    }

    private void requireStatus(PlateSetStatus wanted, String move) {
        if (status != wanted) {
            throw state(move + " while " + status);
        }
    }

    private void requireKeptInUse(String move) {
        if (perRun || status != PlateSetStatus.IN_USE) {
            throw state(move + " unless it is a kept set in use");
        }
    }

    private BusinessException state(String what) {
        return new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID,
                "Plate set " + id + " (" + status + (perRun ? ", made for every run" : "") + ") cannot be " + what,
                List.of(), Map.of("status", status.name(), "plateSetId", id));
    }

    private static BusinessException invalid(String field, String code, String reason) {
        return new BusinessException(ErrorCode.PLATE_SET_INVALID, reason, List.of(new FieldError(field, reason, code)));
    }

    /**
     * SOAT-LUONG-A A2, SOAT-CODE-12 F3 (LUONG-NGHIEP-VU 4.3, table 4.3 and line 289): plates made again because they
     * expired are the customer's; the company bears them only for the quote or order named on the remake that stood on
     * them by their keep-until day ({@code standing}: a quote sent or accepted, or its order not yet in production,
     * never the one that made the plates), and the one who records it says why. Anything else is a waiver, which is
     * Sales' to ask and the Sales Manager's to approve on the quote - never a flag here. Twins:
     * {@code ck_plate_set_expired_borne}, {@code ck_plate_set_expiry_standing}, {@code tg_plate_set_expired_borne}.
     *
     * @throws BusinessException {@code PLATE_SET_INVALID} (field note) with no reason; {@code PLATE_SET_STATE_INVALID}
     *         (reason {@code NO_QUOTE_BEFORE_EXPIRY}) when the quote or order named does not stand on the plates
     */
    /**
     * QUYET-DINH-16-12 C7 U3 (LUONG-NGHIEP-VU 4.3: plates that expire after the customer accepted are the company's):
     * whether a quote or an order stands on expired plates, so the company may bear their remake for it. A quote: SENT
     * or ACCEPTED ({@code live}), sent on or before the keep-until day. An order: live, agreed (its quote sent, else the
     * order placed) on or before the keep-until day, and with a batch still to produce - an earlier batch produced before
     * the plates expired does not keep it out, and the order that carried the making stands too, only in that case.
     * Either way one of its SKUs prints with the set. The SQL twin is {@code ordering.plate_set_expiry_standing}
     * ({@code tg_plate_set_expired_borne}).
     *
     * @param keepUntil      the set's keep-until day; null when nothing limits it by days (never expired: no claim)
     * @param agreedOn       the Vietnam day the quote was sent or the order agreed; null when not found
     * @param batchToProduce an order: a batch left to produce that prints with the set
     *                       ({@code ordering.order_has_batch_printing}, SOAT-CODE-15 P4); a quote: true
     */
    public record ExpiryClaim(LocalDate keepUntil, LocalDate agreedOn, boolean live, boolean printsWithSet,
                              boolean batchToProduce) {

        public boolean stands() {
            return keepUntil != null && agreedOn != null && live && printsWithSet && batchToProduce
                    && !agreedOn.isAfter(keepUntil);
        }
    }

    public static void requireExpiryBorne(String reason, boolean standing) {
        if (reason == null || reason.isBlank()) {
            throw invalid("note", "NotBlank", "Say why the company bears the remake of expired plates");
        }
        if (!standing) {
            throw new BusinessException(ErrorCode.PLATE_SET_STATE_INVALID, "The quote or order named was not sent or "
                    + "agreed for these plates by their keep-until day, or has no batch left to produce: the customer pays "
                    + "the remake (a waiver is the Sales Manager's, on the quote)",
                    List.of(), Map.of("reason", "NO_QUOTE_BEFORE_EXPIRY"));
        }
    }

    /** A cost typed by hand: whole and above 0 ({@code ck_plate_set_cost}). */
    public static BigDecimal requireCost(BigDecimal cost) {
        if (cost == null) {
            throw invalid("cost", "NotNull", "The plate cost is required");
        }
        if (cost.signum() <= 0) {
            throw invalid("cost", "Positive", "The plate cost is above 0");
        }
        BigDecimal whole;
        try {
            whole = cost.setScale(0, java.math.RoundingMode.UNNECESSARY);
        } catch (ArithmeticException notWhole) {
            throw invalid("cost", "Whole", "The plate cost is whole dong");
        }
        if (whole.compareTo(MAX_COST) > 0) {
            throw invalid("cost", "Max", "The plate cost is too large");
        }
        return whole;
    }

    @SuppressWarnings("java:S107")
    private PlateSet with(PlateSetStatus newStatus, UUID holder, LocalDate made,
                          LocalDate keptUntil, Long moreUnits, PlateRetiredKind kind, String reason, UUID by,
                          Instant at) {
        return new PlateSet(id, methodCode, perRun, plateCount, cost, unitPrice, cause, companyBorne, feeOrderId, feeState,
                originSnapshotId, basedOnSetId, baseSetId, newStatus, holder, made, keptUntil, moreUnits,
                kind == null ? retiredKind : kind, kind == null ? retiredReason : reason,
                kind == null ? retiredBy : by, kind == null ? retiredAt : at, note, enteredBy, enteredAt, version);
    }

    private PlateSet withCost(BigDecimal newCost, BigDecimal newUnitPrice) {
        return new PlateSet(id, methodCode, perRun, plateCount, newCost, newUnitPrice, cause, companyBorne, feeOrderId,
                feeState, originSnapshotId, basedOnSetId, baseSetId, status, holderWorkshopId, madeOn, extendedUntil,
                extendedUnits, retiredKind, retiredReason, retiredBy, retiredAt, note, enteredBy, enteredAt, version);
    }
}
