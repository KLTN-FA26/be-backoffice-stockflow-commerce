package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Whether a quote's SKU carries a plate fee (KE-HOACH 3.11.5, 3.11.6; LUONG-NGHIEP-VU 4.3; owner decisions of
 * 15/12/2026): <b>the plate fee is charged once per making of a plate set</b>. It asks the SKU's plate sets, never the
 * SKU's order history (the rule it replaces counted "produced before").
 *
 * <ul>
 *   <li><b>Required</b> when an order of the SKU makes plates and no order still carries that making's fee: a set not
 *       made yet of a design (NEW_DESIGN, PARTIAL, a backfilled one), a customer's remake (REMAKE_EXPIRED,
 *       REMAKE_WORN), and every order of a PER_RUN method - each run is a making, never recorded on an order. Its floor
 *       is the set's cost: the Production Coordinator's figure, also what the line is prefilled with.</li>
 *   <li><b>Refused</b> when nothing is made for the customer: a usable set in use, a making an order carries already
 *       ({@code fee_order_id}), a making the company bears (the workshop's damage, another producer, an expired set
 *       remade after the quote was agreed), or a set another SKU of the same quote is charged for. A refused line is
 *       removed by Sales without any approval: dropping a fee charged elsewhere is not a price below its floor.</li>
 *   <li><b>Not ready</b> when the plates must be made again and the coordinator has not said what it costs (an expired
 *       or worn set with no remake yet), or the SKU has no plate set at all: the quote is drafted, never sent
 *       ({@code QUOTE_PRICING_NOT_READY}, reason {@code PLATE_REMAKE_COST_MISSING} / {@code PLATE_SET_MISSING}).</li>
 * </ul>
 *
 * <p>A making is carried by an order while {@code fee_order_id} names one, except an order cancelled before the set
 * was made: that making is not charged any more ({@code PlateFeeReleaseListener} clears the column after the
 * cancellation; this rule does not wait for it). An order cancelled once the set was made still carries it: the plates
 * exist.</p>
 *
 * <p>When several sets of the SKU are live, the one an order will make wins: a set not made yet before a set in use
 * (a remake is ordered because the set in use cannot print), a PER_RUN set before both (the method makes every run).
 * Pure: the service reads the facts ({@code PlateSetService.feeFacts}) and acts on the verdict.</p>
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
        /** The quote is not sent until the coordinator acts. */
        NOT_READY
    }

    /** Why. */
    public enum Reason {
        /** REQUIRED: a design's plates not made yet (NEW_DESIGN, PARTIAL, BACKFILL). */
        FIRST_MAKING,
        /** REQUIRED: a method whose plates are made for every run. */
        PER_RUN,
        /** REQUIRED: the customer's remake of an expired or worn set (REMAKE_EXPIRED, REMAKE_WORN). */
        REMAKE,
        /** REFUSED: a set in use that is not expired prints the SKU. */
        USABLE_SET,
        /** REFUSED: an order carries this making's fee already. */
        FEE_CARRIED,
        /** REFUSED: the company bears this making. */
        COMPANY_BORNE,
        /** REFUSED: another SKU of the same quote prints with this set and carries its fee. */
        SHARED_ON_QUOTE,
        /** NOT_READY: the plates must be made again and nobody entered the cost of it yet. */
        PLATE_REMAKE_COST_MISSING,
        /** NOT_READY: the SKU has no plate set (none was written at its approval). */
        PLATE_SET_MISSING;

        public Decision decision() {
            return switch (this) {
                case FIRST_MAKING, PER_RUN, REMAKE -> Decision.REQUIRED;
                case USABLE_SET, FEE_CARRIED, COMPANY_BORNE, SHARED_ON_QUOTE -> Decision.REFUSED;
                case PLATE_REMAKE_COST_MISSING, PLATE_SET_MISSING -> Decision.NOT_READY;
            };
        }
    }

    /**
     * One plate set of a SKU, with what is worked out when it is read.
     *
     * @param expired           {@link PlateSet#expired} today (false unless a kept set in use)
     * @param baseLive          for a PARTIAL set: its base set is neither retired nor expired (a PARTIAL set prints with
     *                          its base's other plates); true for any other set
     * @param keepUntil         {@link PlateSet#keepUntil}; null when nothing limits it by days
     * @param remade            a remake of this set exists (it is never made again twice)
     * @param feeOrderCancelled the order {@code fee_order_id} names is CANCELLED
     */
    public record SetFacts(PlateSet set, boolean expired, boolean baseLive, LocalDate keepUntil, boolean remade,
                           boolean feeOrderCancelled) {

        public SetFacts {
            Objects.requireNonNull(set, "set");
        }

        /**
         * An order still carries this making's fee: one is recorded, and it was not cancelled before the set was
         * made (KE-HOACH 3.11.5 "Đơn mang phí").
         */
        public boolean feeCarried() {
            return set.feeOrderId() != null
                    && !(feeOrderCancelled && set.status() == PlateSetStatus.NOT_MADE);
        }

        /** In use, kept, and able to print: not expired, and for a PARTIAL set its base live too. */
        boolean usable() {
            return set.status() == PlateSetStatus.IN_USE && !set.perRun() && !expired && baseLive;
        }
    }

    /**
     * The verdict for one SKU.
     *
     * @param set the making the verdict is about (the set the fee is for, refused for, or to be made again); null only
     *            for PLATE_SET_MISSING
     */
    public record Verdict(String sku, Reason reason, SetFacts set) {

        public Verdict {
            Objects.requireNonNull(sku, "sku");
            Objects.requireNonNull(reason, "reason");
            if (set == null && reason != Reason.PLATE_SET_MISSING) {
                throw new IllegalArgumentException("Only a SKU with no plate set has a verdict about no set");
            }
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

        /** The fee's floor - the set's cost (no markup, KE-HOACH 3.11.5); null unless required. */
        public BigDecimal floor() {
            return required() ? set.set().cost() : null;
        }

        /** What the line starts from when Sales leave it empty: the floor. */
        public BigDecimal prefill() {
            return floor();
        }

        /** The set the fee is charged for; null unless required. */
        public UUID setId() {
            return required() ? set.set().id() : null;
        }

        /** Whether the fee is recorded on the order that carries it (not for a PER_RUN set: every run is charged). */
        public boolean recordedOnOrder() {
            return required() && !set.set().perRun();
        }
    }

    /**
     * The verdict of each of {@code skus} (in the order of the quote's lines), from every plate set of each, retired
     * ones included. A set shared by two SKUs of the quote is charged on the first of them in code order.
     */
    public static Map<String, Verdict> decide(Collection<String> skus, Map<String, List<SetFacts>> setsBySku) {
        Map<String, Verdict> verdicts = new LinkedHashMap<>();
        Set<UUID> charged = new HashSet<>();
        for (String sku : new TreeSet<>(skus)) {
            Verdict verdict = decide(sku, setsBySku.getOrDefault(sku, List.of()));
            if (verdict.required() && !verdict.set().set().perRun() && !charged.add(verdict.set().set().id())) {
                verdict = new Verdict(sku, Reason.SHARED_ON_QUOTE, verdict.set());
            }
            verdicts.put(sku, verdict);
        }
        Map<String, Verdict> inQuoteOrder = new LinkedHashMap<>();
        skus.forEach(sku -> inQuoteOrder.put(sku, verdicts.get(sku)));
        return inQuoteOrder;
    }

    /** The verdict of one SKU from its plate sets. */
    public static Verdict decide(String sku, List<SetFacts> sets) {
        List<SetFacts> live = sets.stream().filter(s -> s.set().live()).toList();
        Optional<SetFacts> perRun = live.stream().filter(s -> s.set().perRun()).findFirst();
        if (perRun.isPresent()) {
            return new Verdict(sku, Reason.PER_RUN, perRun.get());
        }
        Optional<SetFacts> notMade = live.stream().filter(s -> s.set().status() == PlateSetStatus.NOT_MADE)
                .findFirst();
        if (notMade.isPresent()) {
            SetFacts making = notMade.get();
            if (making.set().companyBorne()) {
                return new Verdict(sku, Reason.COMPANY_BORNE, making);
            }
            if (making.feeCarried()) {
                return new Verdict(sku, Reason.FEE_CARRIED, making);
            }
            return new Verdict(sku, making.set().cause().remake() ? Reason.REMAKE : Reason.FIRST_MAKING, making);
        }
        Optional<SetFacts> usable = live.stream().filter(SetFacts::usable).findFirst();
        if (usable.isPresent()) {
            return new Verdict(sku, Reason.USABLE_SET, usable.get());
        }
        Optional<SetFacts> worn = live.stream().filter(s -> s.set().status() == PlateSetStatus.IN_USE).findFirst();
        if (worn.isPresent()) {
            // Expired, or a PARTIAL set whose base cannot print: made again first, at a cost nobody entered yet.
            return new Verdict(sku, Reason.PLATE_REMAKE_COST_MISSING, worn.get());
        }
        Optional<SetFacts> lastRetired = sets.stream().filter(s -> !s.set().live() && !s.remade())
                .max(Comparator.comparing((SetFacts s) -> s.set().retiredAt(),
                        Comparator.nullsFirst(Comparator.<Instant>naturalOrder())));
        if (lastRetired.isPresent()) {
            SetFacts retired = lastRetired.get();
            PlateRetiredKind kind = retired.set().retiredKind();
            if (kind == PlateRetiredKind.DAMAGED_OR_LOST_BY_WORKSHOP) {
                // The workshop's damage is made good by the company: never a plate fee, whenever it is remade.
                return new Verdict(sku, Reason.COMPANY_BORNE, retired);
            }
            return new Verdict(sku, Reason.PLATE_REMAKE_COST_MISSING, retired);
        }
        return sets.isEmpty() ? new Verdict(sku, Reason.PLATE_SET_MISSING, null)
                : new Verdict(sku, Reason.PLATE_REMAKE_COST_MISSING, sets.getFirst());
    }
}
