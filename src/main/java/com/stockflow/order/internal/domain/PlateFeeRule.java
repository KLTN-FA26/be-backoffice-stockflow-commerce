package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Whether a quote's SKU carries a plate fee, and for which makings (KE-HOACH 3.11.5, 3.11.6; LUONG-NGHIEP-VU 4.3; owner
 * decisions of 15/12/2026 and D3; coordinator choices C1, C3): <b>the plate fee is charged once per making of a plate
 * set, to whoever is quoted first for a SKU that prints with it</b>. It asks the SKU's plate sets, never the SKU's order
 * history.
 *
 * <p>A SKU prints with the set an order of it would use ({@link #printing}) and, when that set is built on a base
 * ({@link PlateSet#partial}), with the base's other plates too - and so on down the chain. Every set of that chain
 * whose making nobody pays yet is a <b>making</b> of the SKU's fee (SOAT-CODE-9 #1): a revision quoted before its parent
 * pays for the parent's remade base it prints with; a revision whose own PARTIAL set and base are both still to make
 * pays for both. One fee line per SKU carries them all ({@link Verdict#makings}); its floor is their cost summed.</p>
 *
 * <ul>
 *   <li><b>Required</b> when a making is owed ({@link PlateSet#feeOwed}, QUYET-DINH-16-12 C5): a set not made yet of
 *       a design (NEW_DESIGN, PARTIAL, a backfilled one) or a customer's remake (REMAKE_EXPIRED, REMAKE_WORN; a full
 *       set replacing a PARTIAL set is a REMAKE_WORN) that no order carries; a set made while no order carried it - its
 *       order cancelled before production, or an order signed before the making was decided (SOAT-CODE-12 F1, F5, F6:
 *       production is not stopped, the next quote pays); and every order of a PER_RUN method - each run is a making,
 *       never recorded on an order.</li>
 *   <li><b>Refused</b> when nothing is owed: a usable set in use and every base of it whose making is paid, made
 *       before the rule or the company's, a making an order carries already, a making the company bears, or makings
 *       another SKU of the same quote is charged for. A refused line is removed by Sales without any approval.</li>
 *   <li><b>Not ready</b> when the plates must be made again and the coordinator has not decided it (an expired
 *       or worn set with no remake yet, a base retired or expired with neither a remake nor a full set), when a making
 *       has no cost - no price in the plate price list (never charged as 0, SOAT-CODE-8 #3) - or the SKU has no plate
 *       set at all.</li>
 * </ul>
 *
 * <p>Who pays for a making is the set's stored {@link PlateFeeState}, read as it is: nothing here works it out from
 * the set's history or from its fee order's status. A fee order cancelled before the set was made is given back under
 * the plate locks - by {@code PlateFeeReleaseListener} after the cancellation, or first by whichever path touches the
 * set before it (a production start, a conversion, a remake, a full set) - and only then is the making owed again.</p>
 *
 * <p>Pure: the service reads the facts ({@code PlateSetService.feeFacts}) and acts on the verdict.</p>
 */
public final class PlateFeeRule {

    private PlateFeeRule() {
    }

    /** What a quote does with the SKU's plate-fee line. */
    public enum Decision {
        /** The line must be on the quote (the system adds it, prefilled); below the floor it waits for approval. */
        REQUIRED,
        /** No line may be on the quote: Sales remove it, without approval. */
        REFUSED,
        /** The quote is not sent until someone acts: the coordinator, or for a missing price the Sales Manager. */
        NOT_READY
    }

    /** Why. */
    public enum Reason {
        /** REQUIRED: a design's plates not made yet (NEW_DESIGN, PARTIAL, BACKFILL). */
        FIRST_MAKING,
        /** REQUIRED: a method whose plates are made for every run. */
        PER_RUN,
        /** REQUIRED: the customer's remake of an expired or worn set (REMAKE_EXPIRED, REMAKE_WORN), a full set too. */
        REMAKE,
        /**
         * REQUIRED: a set made while its making was owed - its order cancelled before production, or an order signed
         * before the making was decided printed with it (C5).
         */
        UNPAID_MAKING,
        /** REFUSED: a set in use that is not expired prints the SKU, on bases that can print. */
        USABLE_SET,
        /** REFUSED: an order carries this making's fee already. */
        FEE_CARRIED,
        /** REFUSED: the company bears this making. */
        COMPANY_BORNE,
        /** REFUSED: another SKU of the same quote prints with these sets and carries their fee. */
        SHARED_ON_QUOTE,
        /** NOT_READY: the plates must be made again and the Production Coordinator has not decided it yet. */
        PLATE_REMAKE_COST_MISSING,
        /** NOT_READY: a making the fee is for has no price in the Sales Manager's plate price list. */
        PLATE_COST_MISSING,
        /** NOT_READY: the SKU has no plate set (none was written at its approval). */
        PLATE_SET_MISSING;

        public Decision decision() {
            return switch (this) {
                case FIRST_MAKING, PER_RUN, REMAKE, UNPAID_MAKING -> Decision.REQUIRED;
                case USABLE_SET, FEE_CARRIED, COMPANY_BORNE, SHARED_ON_QUOTE -> Decision.REFUSED;
                case PLATE_REMAKE_COST_MISSING, PLATE_COST_MISSING, PLATE_SET_MISSING -> Decision.NOT_READY;
            };
        }
    }

    /**
     * One plate set, with what is worked out when it is read.
     *
     * @param expired           {@link PlateSet#expired} today (false unless a kept set in use)
     * @param keepUntil         {@link PlateSet#keepUntil}; null when nothing limits it by days
     * @param remade            a remake of this set exists (it is never made again twice)
     * @param base              the facts of its base ({@link PlateSet#baseSetId}); null for a whole set, or a base the
     *                          reader did not find
     */
    public record SetFacts(PlateSet set, boolean expired, LocalDate keepUntil, boolean remade, SetFacts base) {

        public SetFacts {
            Objects.requireNonNull(set, "set");
        }

        /** Its base and theirs, nearest first (none for a whole set); stops at a loop, which the database refuses. */
        public List<SetFacts> bases() {
            List<SetFacts> chain = new ArrayList<>();
            Set<UUID> seen = new java.util.HashSet<>(List.of(set.id()));
            for (SetFacts b = base; b != null && seen.add(b.set().id()); b = b.base()) {
                chain.add(b);
            }
            return chain;
        }

        /** In use, kept, not expired, and every base of it in use and not expired. */
        boolean usable() {
            return set.status() == PlateSetStatus.IN_USE && !set.perRun() && !expired
                    && bases().stream().allMatch(b -> b.set().status() == PlateSetStatus.IN_USE && !b.expired());
        }

        /** Whether the base this set is built on was not found (it should always be). */
        boolean baseMissing() {
            return set.partial() && base == null;
        }
    }

    /** One making a fee is charged for: the set, and why it is made for the customer. */
    public record Making(SetFacts set, Reason reason) {

        public Making {
            Objects.requireNonNull(set, "set");
            if (reason.decision() != Decision.REQUIRED) {
                throw new IllegalArgumentException("A making is charged for a required reason, not " + reason);
            }
            Objects.requireNonNull(set.set().cost(), "A making charged has its cost");
        }

        public UUID setId() {
            return set.set().id();
        }

        public BigDecimal cost() {
            return set.set().cost();
        }

        /** Recorded on the order that carries it: a kept set (a PER_RUN set's every run is charged, nothing recorded). */
        public boolean recordedOnOrder() {
            return !set.set().perRun();
        }
    }

    /**
     * The verdict for one SKU.
     *
     * @param set     the set the verdict is about (the one the SKU prints with, or the link that is not ready); null
     *                only for PLATE_SET_MISSING
     * @param makings what the fee is charged for, nearest first: empty unless required
     */
    public record Verdict(String sku, Reason reason, SetFacts set, List<Making> makings) {

        public Verdict {
            Objects.requireNonNull(sku, "sku");
            Objects.requireNonNull(reason, "reason");
            makings = List.copyOf(makings);
            if (set == null && reason != Reason.PLATE_SET_MISSING) {
                throw new IllegalArgumentException("Only a SKU with no plate set has a verdict about no set");
            }
            if (makings.isEmpty() == (reason.decision() == Decision.REQUIRED)) {
                throw new IllegalArgumentException("A verdict is required exactly when it charges a making");
            }
        }

        /** A verdict charging nothing. */
        public Verdict(String sku, Reason reason, SetFacts set) {
            this(sku, reason, set, List.of());
        }

        public Decision decision() {
            return reason.decision();
        }

        public boolean required() {
            return decision() == Decision.REQUIRED;
        }

        public boolean refused() {
            return decision() == Decision.REFUSED;
        }

        public boolean notReady() {
            return decision() == Decision.NOT_READY;
        }

        /** The fee's floor - what the makings cost, summed (no markup, KE-HOACH 3.11.5); null unless required. */
        public BigDecimal floor() {
            return required() ? makings.stream().map(Making::cost).reduce(BigDecimal.ZERO, BigDecimal::add) : null;
        }

        /** What the line starts from when Sales leave it untouched: the floor. */
        public BigDecimal prefill() {
            return floor();
        }

        /** The first making's set (the line's {@code plate_set_id}); null unless required. */
        public UUID setId() {
            return required() ? makings.getFirst().setId() : null;
        }

        /** The sets the order carrying the fee records ({@code fee_order_id}): the kept ones among the makings. */
        public List<UUID> recordedSets() {
            return makings.stream().filter(Making::recordedOnOrder).map(Making::setId).toList();
        }
    }

    /** {@link #decide(Collection, Map, Collection)} preferring no SKU. */
    public static Map<String, Verdict> decide(Collection<String> skus, Map<String, List<SetFacts>> setsBySku) {
        return decide(skus, setsBySku, Set.of());
    }

    /**
     * The verdict of each of {@code skus} (in the order given), from every plate set of each, retired ones included.
     * A kept making two SKUs of the quote print with is charged once: on a SKU of {@code preferred} - those whose plate
     * fee line is on the quote already (SOAT-CODE-8 #4: a merged quote keeps the line it brought) - else on the first
     * in code order. A SKU left with no making is refused SHARED_ON_QUOTE.
     */
    public static Map<String, Verdict> decide(Collection<String> skus, Map<String, List<SetFacts>> setsBySku,
                                              Collection<String> preferred) {
        Map<String, Verdict> own = new HashMap<>();
        for (String sku : new TreeSet<>(skus)) {
            own.put(sku, decide(sku, setsBySku.getOrDefault(sku, List.of())));
        }
        List<String> order = new ArrayList<>(new TreeSet<>(skus));
        order.sort(Comparator.comparing((String sku) -> !preferred.contains(sku)));   // stable: code order within
        Map<UUID, String> chargedOn = new HashMap<>();
        Map<String, Verdict> verdicts = new HashMap<>();
        for (String sku : order) {
            Verdict verdict = own.get(sku);
            if (!verdict.required()) {
                verdicts.put(sku, verdict);
                continue;
            }
            List<Making> left = verdict.makings().stream()
                    .filter(m -> !m.recordedOnOrder() || chargedOn.putIfAbsent(m.setId(), sku) == null)
                    .toList();
            verdicts.put(sku, left.isEmpty() ? new Verdict(sku, Reason.SHARED_ON_QUOTE, verdict.set())
                    : new Verdict(sku, left.getFirst().reason(), verdict.set(), left));
        }
        Map<String, Verdict> inGivenOrder = new LinkedHashMap<>();
        skus.forEach(sku -> inGivenOrder.put(sku, verdicts.get(sku)));
        return inGivenOrder;
    }

    /** The verdict of one SKU from its plate sets. */
    public static Verdict decide(String sku, List<SetFacts> sets) {
        if (sets.isEmpty()) {
            return new Verdict(sku, Reason.PLATE_SET_MISSING, null);
        }
        Optional<SetFacts> printing = printing(sets);
        if (printing.isEmpty()) {
            SetFacts retired = sets.stream().filter(s -> !s.set().live() && !s.remade())
                    .max(Comparator.comparing((SetFacts s) -> s.set().retiredAt(),
                            Comparator.nullsFirst(Comparator.<Instant>naturalOrder())))
                    .orElse(sets.getFirst());
            // The workshop's damage is made good by the company: never a plate fee, whenever it is remade.
            return new Verdict(sku, retired.set().retiredKind() == PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP
                    ? Reason.COMPANY_BORNE : Reason.PLATE_REMAKE_COST_MISSING, retired);
        }
        SetFacts own = printing.get();
        List<Making> makings = new ArrayList<>();
        Reason refusal = null;
        List<SetFacts> chain = new ArrayList<>(List.of(own));
        chain.addAll(own.bases());
        for (SetFacts link : chain) {
            Link judged = judge(link);
            if (judged.reason().decision() == Decision.NOT_READY) {
                return new Verdict(sku, judged.reason(), link);
            }
            if (judged.reason().decision() == Decision.REQUIRED) {
                makings.add(new Making(link, judged.reason()));
            } else if (refusal == null) {
                refusal = judged.reason();
            }
            if (link.baseMissing()) {
                return new Verdict(sku, Reason.PLATE_REMAKE_COST_MISSING, link);
            }
        }
        return makings.isEmpty() ? new Verdict(sku, refusal, own)
                : new Verdict(sku, makings.getFirst().reason(), own, makings);
    }

    /**
     * The set an order of the SKU prints with, among its live sets: one made for every run (the method makes every
     * run), else one not made yet (a remake is ordered because the set in use cannot print), else a usable one in use,
     * else one in use (expired, or on a base that cannot print); empty when every set is retired.
     */
    public static Optional<SetFacts> printing(List<SetFacts> sets) {
        List<SetFacts> live = sets.stream().filter(s -> s.set().live()).toList();
        return live.stream().filter(s -> s.set().perRun()).findFirst()
                .or(() -> live.stream().filter(s -> s.set().status() == PlateSetStatus.NOT_MADE).findFirst())
                .or(() -> live.stream().filter(SetFacts::usable).findFirst())
                .or(() -> live.stream().filter(s -> s.set().status() == PlateSetStatus.IN_USE).findFirst());
    }

    /**
     * The day the customer is told the plates of a SKU are kept until (decision of 19/12/2026): the <b>earliest</b>
     * keep-until day among the sets the SKU prints with - the set {@link #printing} names and every base under it -
     * the day up to which every plate it needs is surely kept. The back office's quote screen and the customer's
     * portal both read this one day.
     *
     * <p>Empty - nothing to show - when no set prints it, when a link is made for every run, not made yet or retired,
     * when a base was not found, when a link is worn by use (made again whatever the date, LUONG-NGHIEP-VU 4.3), or
     * when no link is limited by days. A day already past stays: the plates were kept until then.</p>
     *
     * @param today the business day, to tell a set worn by use from one past its day
     */
    public static Optional<LocalDate> keptUntil(List<SetFacts> sets, LocalDate today) {
        Objects.requireNonNull(today, "today");
        Optional<SetFacts> printing = printing(sets);
        if (printing.isEmpty()) {
            return Optional.empty();
        }
        List<SetFacts> chain = new ArrayList<>(List.of(printing.get()));
        chain.addAll(printing.get().bases());
        LocalDate earliest = null;
        for (SetFacts link : chain) {
            PlateSet set = link.set();
            if (set.perRun() || set.status() != PlateSetStatus.IN_USE || link.baseMissing()) {
                return Optional.empty();
            }
            LocalDate keep = link.keepUntil();
            boolean pastItsDay = keep != null && keep.isBefore(today);
            if (link.expired() && !pastItsDay) {
                return Optional.empty();   // worn by use: no day keeps it
            }
            if (keep != null && (earliest == null || keep.isBefore(earliest))) {
                earliest = keep;
            }
        }
        return Optional.ofNullable(earliest);
    }

    private record Link(Reason reason) {
    }

    /** One link of the chain a SKU prints with: a making to charge, nothing to charge (why), or not ready (why). */
    private static Link judge(SetFacts link) {
        PlateSet set = link.set();
        if (set.status() == PlateSetStatus.RETIRED) {
            // A base retired and neither made again (it would have been adopted) nor replaced by a full set.
            return new Link(Reason.PLATE_REMAKE_COST_MISSING);
        }
        if (set.perRun()) {
            return new Link(set.costEntered() ? Reason.PER_RUN : Reason.PLATE_COST_MISSING);
        }
        if (set.status() == PlateSetStatus.NOT_MADE) {
            return switch (set.feeState()) {
                case BORNE -> new Link(Reason.COMPANY_BORNE);
                case CARRIED -> new Link(Reason.FEE_CARRIED);
                case OWED -> new Link(!set.costEntered() ? Reason.PLATE_COST_MISSING
                        : set.cause().remake() ? Reason.REMAKE : Reason.FIRST_MAKING);
                // ck_plate_set_fee_state: a kept set not made is never NONE.
                case NONE -> throw new IllegalStateException("Plate set " + set.id() + " not made owes nothing");
            };
        }
        // IN_USE, kept.
        if (link.expired()) {
            return new Link(Reason.PLATE_REMAKE_COST_MISSING);
        }
        if (set.feeOwed()) {
            return new Link(set.costEntered() ? Reason.UNPAID_MAKING : Reason.PLATE_COST_MISSING);
        }
        return new Link(Reason.USABLE_SET);
    }
}
