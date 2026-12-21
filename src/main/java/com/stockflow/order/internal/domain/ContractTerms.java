package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.domain.Money;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.api.DefaultPaymentSchedule;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The rules a contract's delivery schedule and payment plan keep against their order (kltn-docs 14 §4.3 steps 11-12,
 * BR-13, BR-23; 15 BR-12, BR-18). Pure: the order is read, never changed. The database checks the same rules when the
 * transaction commits ({@code ordering.check_sales_contract_terms}); here they are checked first, so a refusal names
 * every rule broken, by field, instead of the first one the database met.
 */
public final class ContractTerms {

    private static final BigDecimal HUNDRED = new BigDecimal("100");
    /** Batches and installments a contract may have; the database states the same ({@code ck_*_seq}). */
    public static final int MAX_ROWS = 20;

    /** A batch as Sales enters it, in delivery order: its window (both days or neither) and its cartons. */
    public record BatchEntry(LocalDate windowStart, LocalDate windowEnd, List<LineEntry> lines) {

        public BatchEntry {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    /** Cartons of one order line in a batch. */
    public record LineEntry(UUID orderLineId, Integer cartons) { }

    /**
     * An installment as Sales enters it, in order: an amount or a share of the total with tax - one of the two - and a
     * milestone.
     *
     * @param dueDays          days after the milestone; left out: {@code DefaultPaymentSchedule.DEFAULT_ON_SIGNING_DUE_DAYS} (3) on
     *                         signing, the customer's credit term after delivery; never for BEFORE_DELIVERY, which has no due day
     * @param deliveryBatchSeq the delivery batch it is tied to (BEFORE_DELIVERY / AFTER_DELIVERY only); null for none
     */
    public record InstallmentEntry(String name, PaymentMilestone milestone, BigDecimal amount, BigDecimal percent,
                                   Integer dueDays, Integer deliveryBatchSeq) { }

    private ContractTerms() {
    }

    /**
     * The schedule a new contract starts from (14 §4.3 step 11): one batch of every carton of the order, its window the
     * day the customer asked for - none when they asked for none, and Sales enters it (BR-19).
     */
    public static List<DeliveryBatch> defaultSchedule(Order order) {
        LocalDate asked = order.lines().stream().map(OrderLine::requestedDeliveryDate).filter(Objects::nonNull)
                .min(LocalDate::compareTo).orElse(null);
        List<DeliveryBatch.Line> lines = order.lines().stream()
                .map(line -> new DeliveryBatch.Line(Identifiers.newId(), line.id(), line.cartons())).toList();
        return List.of(new DeliveryBatch(Identifiers.newId(), 1, asked, asked, lines));
    }

    /**
     * Owner decision 21/12/2026 (replacing C1 of 29/11): the schedule a new contract of an order drawn from a pricing
     * request starts from - the request's batches, each line's cartons in each, and the day the customer asked for each
     * batch as its window ({@code deliveryDates}; the first batch, when none was listed, the requested delivery date or
     * else the day the order's lines asked, as {@link #defaultSchedule}; a later batch with no day has no window yet,
     * Sales enter it before sending). Sales edit it freely afterwards. A one-batch request gives the default schedule.
     *
     * <p>Empty - and the contract starts from {@link #defaultSchedule} as before - unless the request still describes the
     * order exactly: every order line names a line of {@code request}, each request line once, and its cartons over the
     * request's batches are the order line's. An order changed since its quote (a supplement applied) or a quote of
     * before is never guessed at. The batches are checked by {@link #schedule}, the rule an edit keeps; one it would
     * refuse is not offered either.</p>
     */
    public static java.util.Optional<List<DeliveryBatch>> requestedSchedule(Order order, PricingRequest request) {
        if (request == null || !request.id().equals(order.pricingRequestId())) {
            return java.util.Optional.empty();
        }
        Map<UUID, PricingRequestLine> asked = new HashMap<>();
        request.lines().forEach(line -> asked.put(line.id(), line));
        int batches = request.batchCount();
        Set<UUID> used = new HashSet<>();
        List<List<LineEntry>> perBatch = new ArrayList<>();
        for (int k = 0; k < batches; k++) {
            perBatch.add(new ArrayList<>());
        }
        for (OrderLine line : order.lines()) {
            PricingRequestLine from = line.pricingRequestLineId() == null ? null : asked.get(line.pricingRequestLineId());
            List<Integer> split = from == null ? null : from.batchCartons();
            if (from == null || !used.add(from.id()) || line.cartons() == null || split == null
                    || split.size() != batches || split.stream().anyMatch(c -> c == null || c < 0)
                    || split.stream().mapToLong(Integer::longValue).sum() != line.cartons()) {
                return java.util.Optional.empty();
            }
            for (int k = 0; k < batches; k++) {
                if (split.get(k) > 0) {
                    perBatch.get(k).add(new LineEntry(line.id(), split.get(k)));
                }
            }
        }
        if (used.size() != asked.size()) {
            return java.util.Optional.empty();
        }
        List<LocalDate> dates = request.deliveryDates();
        // The first batch without a day listed takes the day asked, as the default schedule's one batch does.
        LocalDate firstDay = request.requestedDeliveryDate() != null ? request.requestedDeliveryDate()
                : order.lines().stream().map(OrderLine::requestedDeliveryDate).filter(Objects::nonNull)
                .min(LocalDate::compareTo).orElse(null);
        List<BatchEntry> entries = new ArrayList<>();
        for (int k = 0; k < batches; k++) {
            LocalDate day = k < dates.size() ? dates.get(k) : k == 0 ? firstDay : null;
            entries.add(new BatchEntry(day, day, perBatch.get(k)));
        }
        try {
            return java.util.Optional.of(schedule(order, entries));
        } catch (BusinessException refused) {
            return java.util.Optional.empty();
        }
    }

    /**
     * The batches Sales entered, numbered 1..n in the order given (BR-23): at least one; each with at least one carton,
     * of lines of this order, each line once; for every line the cartons over the batches make the line's; a window has
     * both its days, the first no later than the last; a batch starts no earlier than the one before.
     *
     * @throws BusinessException {@code DELIVERY_SCHEDULE_INVALID}, naming every rule broken
     */
    public static List<DeliveryBatch> schedule(Order order, List<BatchEntry> entries) {
        List<FieldError> errors = new ArrayList<>();
        if (entries == null || entries.isEmpty() || entries.size() > MAX_ROWS) {
            throw invalidSchedule(List.of(FieldError.localized("deliverySchedule", "1 to " + MAX_ROWS
                    + " delivery batches", "BR-23", "refusal.contract.schedule.count", MAX_ROWS)));
        }
        Map<UUID, OrderLine> lines = new HashMap<>();
        order.lines().forEach(line -> lines.put(line.id(), line));
        Map<UUID, Integer> planned = new HashMap<>();
        List<DeliveryBatch> batches = new ArrayList<>();
        LocalDate previousStart = null;
        for (int i = 0; i < entries.size(); i++) {
            BatchEntry entry = entries.get(i);
            String field = "deliverySchedule[" + i + "]";
            if (entry == null) {
                errors.add(FieldError.localized(field, "a delivery batch", "NotNull",
                        "refusal.contract.schedule.batchMissing"));
                continue;
            }
            if ((entry.windowStart() == null) != (entry.windowEnd() == null)) {
                errors.add(FieldError.localized(field + ".windowEnd", "a window has both its days, or neither yet",
                        "BR-23", "refusal.contract.schedule.windowBoth", i + 1));
            } else if (entry.windowStart() != null && entry.windowStart().isAfter(entry.windowEnd())) {
                errors.add(FieldError.localized(field + ".windowEnd", "not before the window's first day", "BR-23",
                        "refusal.contract.schedule.windowOrder", i + 1));
            }
            if (entry.windowStart() != null && previousStart != null && entry.windowStart().isBefore(previousStart)) {
                errors.add(FieldError.localized(field + ".windowStart", "a batch starts no earlier than the one before",
                        "BR-23", "refusal.contract.schedule.startOrder", i + 1));
            }
            if (entry.windowStart() != null) {
                previousStart = entry.windowStart();
            }
            if (entry.lines().isEmpty()) {
                errors.add(FieldError.localized(field + ".lines", "at least one carton", "BR-23",
                        "refusal.contract.schedule.batchEmpty", i + 1));
            }
            Set<UUID> seen = new HashSet<>();
            List<DeliveryBatch.Line> batchLines = new ArrayList<>();
            for (int j = 0; j < entry.lines().size(); j++) {
                LineEntry line = entry.lines().get(j);
                String lineField = field + ".lines[" + j + "]";
                if (line == null || line.orderLineId() == null || !lines.containsKey(line.orderLineId())) {
                    errors.add(FieldError.localized(lineField + ".orderLineId", "a line of order "
                            + order.orderNumber(), "BR-23", "refusal.contract.schedule.lineUnknown", i + 1,
                            order.orderNumber().value()));
                    continue;
                }
                if (!seen.add(line.orderLineId())) {
                    errors.add(FieldError.localized(lineField + ".orderLineId", "each line once in a batch", "BR-23",
                            "refusal.contract.schedule.lineTwice", i + 1));
                    continue;
                }
                if (line.cartons() == null || line.cartons() < 1) {
                    errors.add(FieldError.localized(lineField + ".cartons", "a whole number of cartons, at least 1",
                            "BR-23", "refusal.contract.schedule.cartons", i + 1));
                    continue;
                }
                planned.merge(line.orderLineId(), line.cartons(), Integer::sum);
                batchLines.add(new DeliveryBatch.Line(Identifiers.newId(), line.orderLineId(), line.cartons()));
            }
            if (errors.isEmpty()) {
                batches.add(new DeliveryBatch(Identifiers.newId(), i + 1, entry.windowStart(), entry.windowEnd(),
                        batchLines));
            }
        }
        for (OrderLine line : order.lines()) {
            int over = planned.getOrDefault(line.id(), 0);
            if (!Objects.equals(line.cartons(), over)) {
                errors.add(FieldError.localized("deliverySchedule", "%s: %d carton(s) over the batches, the order "
                        .formatted(line.sku().code(), over) + "has " + line.cartons(), "BR-23",
                        "refusal.contract.schedule.cartonsMismatch", line.sku().code(), over, line.cartons()));
            }
        }
        if (!errors.isEmpty()) {
            throw invalidSchedule(errors);
        }
        return List.copyOf(batches);
    }

    /**
     * A contract is sent with every window known and none in the past (BR-23): the customer reads when each batch comes.
     *
     * @throws BusinessException {@code DELIVERY_SCHEDULE_INVALID}
     */
    public static void requireWindows(List<DeliveryBatch> batches, LocalDate today) {
        List<FieldError> errors = windowErrors(batches, today);
        if (!errors.isEmpty()) {
            throw invalidSchedule(errors);
        }
    }

    /**
     * What {@link #requireWindows} refuses, one field error per batch: a window missing, or one starting before
     * {@code today}. Read alone by the contract's send readiness (plan 2 of 2026-12-04, section A), so that what is shown
     * before sending and what sending refuses are the same rule.
     */
    public static List<FieldError> windowErrors(List<DeliveryBatch> batches, LocalDate today) {
        List<FieldError> errors = new ArrayList<>();
        for (DeliveryBatch batch : batches) {
            String field = "deliverySchedule[" + (batch.seq() - 1) + "]";
            if (!batch.hasWindow()) {
                errors.add(FieldError.localized(field + ".windowStart", "the delivery window, before the contract is "
                        + "sent", "BR-23", "refusal.contract.schedule.windowMissing", batch.seq()));
            } else if (batch.windowStart().isBefore(today)) {
                errors.add(FieldError.localized(field + ".windowStart", "not in the past when the contract is sent",
                        "BR-23", "refusal.contract.schedule.windowPast", batch.seq()));
            }
        }
        return errors;
    }

    /**
     * The payment plan Sales entered, numbered 1..n in the order given (BR-13, 15 BR-18): at least one installment, each
     * with a name, a milestone and an amount or a share of the order's total with tax; a share is rounded to the dong.
     * The amounts add up to the total; when they miss it only by what rounding the shares can leave - half a dong each,
     * so at most {@code shares / 2} dong - the last installment takes the difference (14 §4.3 step 12, §6 "Tổng các đợt
     * lệch tổng tiền đơn (do làm tròn %)"), whether the plan is all shares or mixes shares with amounts. A plan of
     * amounts only is never adjusted: an amount is what Sales typed. Only BEFORE_DELIVERY / AFTER_DELIVERY name a
     * delivery batch, one of the schedule's.
     *
     * @param batches        how many delivery batches the schedule has
     * @param creditApproved whether accounting approved credit for the customer: AFTER_DELIVERY needs it (15 BR-12)
     * @param creditTermDays the customer's credit term, an AFTER_DELIVERY installment's due days when left out
     * @throws BusinessException {@code PAYMENT_PLAN_INVALID}, naming every rule broken;
     *                           {@code PAYMENT_SCHEDULE_NEEDS_CREDIT}
     */
    public static List<PlannedInstallment> plan(Order order, int batches, List<InstallmentEntry> entries,
                                                boolean creditApproved, Integer creditTermDays) {
        Money total = order.total();
        if (entries == null || entries.isEmpty() || entries.size() > MAX_ROWS) {
            throw invalidPlan(List.of(FieldError.localized("paymentPlan", "1 to " + MAX_ROWS + " installments",
                    "BR-13", "refusal.contract.plan.count", MAX_ROWS)));
        }
        List<FieldError> errors = new ArrayList<>();
        List<Money> amounts = new ArrayList<>();
        int shares = 0;
        boolean afterDelivery = false;
        for (int i = 0; i < entries.size(); i++) {
            InstallmentEntry entry = entries.get(i);
            String field = "paymentPlan[" + i + "]";
            if (entry == null) {
                errors.add(FieldError.localized(field, "an installment", "NotNull",
                        "refusal.contract.plan.installmentMissing"));
                amounts.add(null);
                continue;
            }
            if (entry.name() == null || entry.name().isBlank() || entry.name().strip().length() > 100) {
                errors.add(FieldError.localized(field + ".name", "a name of at most 100 characters", "BR-13",
                        "refusal.contract.plan.name", i + 1));
            }
            if (entry.milestone() == null) {
                errors.add(FieldError.localized(field + ".milestone", "ON_SIGNING, BEFORE_DELIVERY or AFTER_DELIVERY",
                        "BR-13", "refusal.contract.plan.milestone", i + 1));
            }
            afterDelivery |= entry.milestone() == PaymentMilestone.AFTER_DELIVERY;
            if (entry.deliveryBatchSeq() != null) {
                if (entry.milestone() == PaymentMilestone.ON_SIGNING) {
                    errors.add(FieldError.localized(field + ".deliveryBatchSeq", "an installment on signing is tied "
                            + "to no delivery batch", "BR-13", "refusal.contract.plan.onSigningNoBatch", i + 1));
                } else if (entry.deliveryBatchSeq() < 1 || entry.deliveryBatchSeq() > batches) {
                    errors.add(FieldError.localized(field + ".deliveryBatchSeq", "a delivery batch of the schedule, "
                            + "1 to " + batches, "BR-13", "refusal.contract.plan.batchRange", i + 1, batches));
                }
            }
            if (entry.dueDays() != null && (entry.milestone() == PaymentMilestone.BEFORE_DELIVERY
                    || entry.dueDays() < 0 || entry.dueDays() > 365)) {
                boolean beforeDelivery = entry.milestone() == PaymentMilestone.BEFORE_DELIVERY;
                errors.add(FieldError.localized(field + ".dueDays", beforeDelivery
                        ? "an installment before delivery has no due day: it blocks the handover until paid"
                        : "0 to 365 days", "BR-13", beforeDelivery ? "refusal.contract.plan.beforeDeliveryNoDueDays"
                        : "refusal.contract.plan.dueDays", i + 1));
            }
            if ((entry.amount() == null) == (entry.percent() == null)) {
                errors.add(FieldError.localized(field, "an amount or a share of the total, one of the two", "BR-13",
                        "refusal.contract.plan.amountOrPercent", i + 1));
                amounts.add(null);
                continue;
            }
            if (entry.amount() != null) {
                if (entry.amount().signum() <= 0 || entry.amount().stripTrailingZeros().scale() > 0) {
                    errors.add(FieldError.localized(field + ".amount", "whole dong, more than 0", "BR-13",
                            "refusal.contract.plan.amount", i + 1));
                    amounts.add(null);
                } else {
                    amounts.add(new Money(entry.amount(), total.currency()));
                }
            } else if (entry.percent().signum() <= 0 || entry.percent().compareTo(HUNDRED) > 0
                    || entry.percent().stripTrailingZeros().scale() > 2) {
                errors.add(FieldError.localized(field + ".percent", "more than 0, at most 100, two decimals at most",
                        "BR-13", "refusal.contract.plan.percent", i + 1));
                amounts.add(null);
            } else {
                shares++;
                amounts.add(new Money(total.amount().multiply(entry.percent())
                        .divide(HUNDRED, 0, RoundingMode.HALF_UP), total.currency()));
            }
        }
        if (afterDelivery && !creditApproved) {
            throw new BusinessException(ErrorCode.PAYMENT_SCHEDULE_NEEDS_CREDIT, ("Order %s: an installment after "
                    + "delivery is credit, and accounting has approved none for this customer").formatted(
                    order.orderNumber())).localized("refusal.contract.needsCredit", order.orderNumber().value());
        }
        if (errors.isEmpty() && shares > 0) {
            // 14 §4.3 step 12: shares rounded to the dong, what the rounding left on the last. Each share is off by at
            // most half a dong, so a plan meant to add up misses by no more than shares / 2; one further off is wrong,
            // and refused below with what it adds up to.
            Money planned = amounts.stream().reduce(Money.zero(total.currency()), Money::plus);
            BigDecimal off = total.amount().subtract(planned.amount());
            if (off.signum() != 0 && off.abs().compareTo(BigDecimal.valueOf(shares / 2)) <= 0) {
                int last = amounts.size() - 1;
                amounts.set(last, new Money(amounts.get(last).amount().add(off), total.currency()));
                if (amounts.get(last).amount().signum() <= 0) {
                    errors.add(FieldError.localized("paymentPlan[" + last + "]", "leaves nothing for the last "
                            + "installment", "BR-13", "refusal.contract.plan.lastEmpty", last + 1));
                }
            }
        }
        if (errors.isEmpty()) {
            Money planned = amounts.stream().reduce(Money.zero(total.currency()), Money::plus);
            if (!planned.equals(total)) {
                errors.add(FieldError.localized("paymentPlan", "the installments add up to %s; the order's total "
                        .formatted(planned.amount().toPlainString()) + "with tax is " + total.amount().toPlainString(),
                        "BR-13", "refusal.contract.plan.totalMismatch", planned.amount(), total.amount()));
            }
        }
        if (!errors.isEmpty()) {
            throw invalidPlan(errors);
        }
        List<PlannedInstallment> plan = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            InstallmentEntry entry = entries.get(i);
            // Left out: an AFTER_DELIVERY installment falls due after the customer's credit term; one ON_SIGNING after
            // the days a schedule gives when it says nothing (15 §4.1 "ngày ký + N ngày") - not 0, or the installment
            // Sales added was overdue the morning after signing and held the customer's next contract for credit
            // (15 BR-11), as the default plan's own deposit was before it took the same days.
            Integer dueDays = entry.milestone() == PaymentMilestone.BEFORE_DELIVERY ? null
                    : entry.dueDays() != null ? entry.dueDays()
                    : entry.milestone() == PaymentMilestone.AFTER_DELIVERY && creditTermDays != null ? creditTermDays
                    : entry.milestone() == PaymentMilestone.ON_SIGNING
                            ? Integer.valueOf(DefaultPaymentSchedule.DEFAULT_ON_SIGNING_DUE_DAYS)
                    : Integer.valueOf(0);
            plan.add(new PlannedInstallment(Identifiers.newId(), i + 1, entry.name().strip(), entry.milestone(),
                    entry.percent(), amounts.get(i), dueDays, entry.deliveryBatchSeq()));
        }
        return List.copyOf(plan);
    }

    /**
     * What each batch's goods are worth with tax, by batch number - the amount an installment tied to it starts from
     * (BR-13): a line's cartons in a batch are a share of the line with tax, cut so that the shares of a line over the
     * batches add up to the line exactly. The fee lines belong to no batch.
     */
    public static Map<Integer, Money> batchValues(Order order, List<DeliveryBatch> batches) {
        Map<Integer, Money> values = new LinkedHashMap<>();
        Map<UUID, Integer> before = new HashMap<>();
        for (DeliveryBatch batch : batches) {
            Money value = Money.zero(order.total().currency());
            for (OrderLine line : order.lines()) {
                int cartons = batch.cartonsOf(line.id());
                if (cartons == 0 || line.unitsPerCarton() == null) {
                    continue;
                }
                int from = before.getOrDefault(line.id(), 0);
                int to = Math.min(line.quantity(), from + cartons * line.unitsPerCarton());
                value = value.plus(line.grossBetween(from, to));
                before.put(line.id(), to);
            }
            values.put(batch.seq(), value);
        }
        return values;
    }

    /**
     * The plan again, each installment tied to a delivery batch at the amount that batch suggests (14 §4.3 step 12,
     * BR-13; DS-02b): after the batches changed, an installment Sales tied to batch 2 would otherwise still ask what the
     * old batch 2 was worth. What the untied installments take - amounts as typed, shares of the total - stays; the rest
     * of the total is shared over the tied ones as their batches' goods are worth with tax ({@link #batchValues}), so the
     * plan still adds up to the total: when the untied ones take exactly the fee lines, each tied installment is its
     * batch's value, which is what BR-13 suggests. Each is rounded to the dong; the last tied one takes what the
     * rounding left, so the untied shares keep the amounts the contract shows. Two installments tied to one batch share
     * its value equally.
     *
     * @param plan the plan as it stands, read back as entries
     * @return the plan's entries with the tied ones' amounts suggested, ready for {@link #plan}; unchanged when none is
     *         tied
     * @throws BusinessException {@code PAYMENT_PLAN_INVALID} when the untied installments already take the whole total,
     *                           or a tied one names a batch the schedule does not have
     */
    public static List<InstallmentEntry> suggestTied(Order order, List<DeliveryBatch> batches,
                                                     List<InstallmentEntry> plan) {
        Money total = order.total();
        Map<Integer, Money> values = batchValues(order, batches);
        List<Integer> tied = new ArrayList<>();
        Map<Integer, Integer> perBatch = new HashMap<>();
        Money untied = Money.zero(total.currency());
        for (int i = 0; i < plan.size(); i++) {
            InstallmentEntry entry = plan.get(i);
            if (entry.milestone() != PaymentMilestone.ON_SIGNING && entry.deliveryBatchSeq() != null) {
                if (!values.containsKey(entry.deliveryBatchSeq())) {
                    throw invalidPlan(List.of(FieldError.localized("paymentPlan[" + i + "].deliveryBatchSeq",
                            "a delivery batch of the schedule, 1 to " + batches.size(), "BR-13",
                            "refusal.contract.plan.batchRange", i + 1, batches.size())));
                }
                tied.add(i);
                perBatch.merge(entry.deliveryBatchSeq(), 1, Integer::sum);
            } else if (entry.amount() != null) {
                untied = untied.plus(new Money(entry.amount(), total.currency()));
            } else if (entry.percent() != null) {
                untied = untied.plus(new Money(total.amount().multiply(entry.percent())
                        .divide(HUNDRED, 0, RoundingMode.HALF_UP), total.currency()));
            }
        }
        if (tied.isEmpty()) {
            return List.copyOf(plan);
        }
        Money rest = total.minus(untied);
        BigDecimal worth = tied.stream().map(i -> values.get(plan.get(i).deliveryBatchSeq()).amount()
                        .divide(BigDecimal.valueOf(perBatch.get(plan.get(i).deliveryBatchSeq())), 10, RoundingMode.HALF_UP))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (rest.amount().signum() <= 0 || worth.signum() <= 0) {
            throw invalidPlan(List.of(FieldError.localized("paymentPlan", ("the installments tied to no delivery "
                    + "batch take %s of the total %s: nothing is left for those tied to one").formatted(
                    untied.amount().toPlainString(), total.amount().toPlainString()), "BR-13",
                    "refusal.contract.plan.nothingLeftForTied", untied.amount(), total.amount())));
        }
        List<InstallmentEntry> suggested = new ArrayList<>(plan);
        BigDecimal given = BigDecimal.ZERO;
        for (int k = 0; k < tied.size(); k++) {
            int i = tied.get(k);
            InstallmentEntry entry = plan.get(i);
            BigDecimal amount;
            if (k == tied.size() - 1) {
                amount = rest.amount().subtract(given);
            } else {
                BigDecimal share = values.get(entry.deliveryBatchSeq()).amount()
                        .divide(BigDecimal.valueOf(perBatch.get(entry.deliveryBatchSeq())), 10, RoundingMode.HALF_UP);
                amount = rest.amount().multiply(share).divide(worth, 0, RoundingMode.HALF_UP);
                given = given.add(amount);
            }
            suggested.set(i, new InstallmentEntry(entry.name(), entry.milestone(), amount.setScale(0,
                    RoundingMode.UNNECESSARY), null, entry.dueDays(), entry.deliveryBatchSeq()));
        }
        return List.copyOf(suggested);
    }

    /** The refusal of a schedule breaking {@code errors}: {@code DELIVERY_SCHEDULE_INVALID}, naming every field. */
    static BusinessException invalidSchedule(List<FieldError> errors) {
        return new BusinessException(ErrorCode.DELIVERY_SCHEDULE_INVALID,
                "The delivery schedule breaks " + errors.size() + " rule(s) (14 BR-23)", errors, Map.of(),
                "refusal.contract.scheduleInvalid", errors.size());
    }

    private static BusinessException invalidPlan(List<FieldError> errors) {
        return new BusinessException(ErrorCode.PAYMENT_PLAN_INVALID,
                "The payment plan breaks " + errors.size() + " rule(s) (14 BR-13)", errors, Map.of(),
                "refusal.contract.planInvalid", errors.size());
    }
}
