package com.stockflow.order.internal.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Where a customer's quote request stands, step by step (B4.1; KE-HOACH 8.1, LUONG-NGHIEP-VU 7.1): who holds each of
 * the seven steps, since when, and whether it is overdue - so that Sales and the customer see which step a quote is at
 * and who holds it. Pure: the facts are read by {@code QuoteRequestProgressService}, the steps are decided here.
 *
 * <p>The steps are not a strict sequence: a draft may be written while a SKU still waits for its cost, and sending
 * is what that blocks (BR-Q14). So a later step becomes CURRENT only once the earlier one is DONE, except the design
 * steps, which advance per design ("2/3"). Once the quote was sent, every step before it is DONE whatever happened
 * since - a cost sheet that expired after sending does not move the request back to costing.</p>
 *
 * <p>{@code since} is when the step's holder began to hold it: set on a CURRENT step only. {@code overdue} is past the
 * step's deadline: the pricing request's due time (costing), the price review's due time (price review), the quote's
 * validity (sent). The other steps have none today. Costing is the Accountant's only while one of its unpriced SKUs
 * has an open pricing request; with none open it is Sales', who ask for the cost; with neither a live quote nor an
 * open request nobody holds it.</p>
 *
 * <p>The customer's version ({@link #forCustomer()}) folds costing, drafting and the price review into one step,
 * "preparing the quote", whose phase is PRICING ("Đang tính giá") while a cost or a price approval is awaited and
 * DRAFTING ("Đang soạn báo giá") while Sales write it - and names no internal role but Sales, the coordinator and the
 * customer. It carries no word or figure of cost, floor or margin, and is never marked overdue: who is late inside the
 * company is not the customer's to read (LUONG 5).</p>
 */
public final class QuoteRequestProgress {

    /** The seven steps of KE-HOACH 8.1, in order. */
    public enum StepKey { SALES_REVIEW, TECHNICAL_REVIEW, COSTING, DRAFTING, PRICE_REVIEW, SENT, CUSTOMER_ANSWER }

    /**
     * DONE, CURRENT (held now), TODO (not reached), SKIPPED (passed without being needed: a price review of a quote
     * sent with every price at or above its floor).
     */
    public enum State { DONE, CURRENT, TODO, SKIPPED }

    /** Who holds a step; CUSTOMER on the design step means a design is back with the customer (returned or unsent). */
    public enum HolderRole { SALES, PRODUCTION_COORDINATOR, ACCOUNTANT, SALES_MANAGER, CUSTOMER }

    /** The customer's five steps. */
    public enum CustomerStepKey { SALES_REVIEW, TECHNICAL_REVIEW, PREPARING_QUOTE, SENT, CUSTOMER_ANSWER }

    /** What the customer's "preparing the quote" step is doing now. */
    public enum Phase { PRICING, DRAFTING }

    /** The customer's answer a step records: ACCEPTED, or CHANGES_REQUESTED. */
    public enum Outcome { ACCEPTED, CHANGES_REQUESTED }

    /**
     * One design of the request.
     *
     * @param designStatus    DRAFT, SALES_REVIEW, PENDING_REVIEW, APPROVED or ARCHIVED (an archived line is not
     *                        counted)
     * @param statusSince     since when it is in that status; null when unknown
     * @param priced          an approved design whose SKU has a cost sheet in force pricing its cartons today
     * @param costRequestOpenedAt the open pricing request of its SKU, if any: when it opened
     * @param costRequestDueAt    and when it is due
     */
    public record Line(String designStatus, Instant statusSince, boolean priced, Instant costRequestOpenedAt,
                       Instant costRequestDueAt) {

        public Line {
            Objects.requireNonNull(designStatus, "designStatus");
        }

        boolean is(String status) {
            return status.equals(designStatus);
        }

        boolean approved() {
            return is("APPROVED");
        }
    }

    /**
     * The quote that answers the request (the one drawn from it, or the one a merge ask was absorbed into).
     *
     * @param status               the status as the customer and Sales see it (a sent quote past its validity is
     *                             EXPIRED)
     * @param priceReviewPending   the draft waits for the Sales Manager to approve its prices
     * @param reviewSubmittedAt    the pending review: when it was submitted
     * @param reviewDueAt          and when it is due
     * @param reviewApproved       the price review of the revision sent was approved (else it was not needed)
     * @param sentAt               when it was last sent; null if never
     * @param respondedAt          when the customer last answered; null if never
     * @param backToDraftAt        when a sent quote became a draft again (the customer's answer it was reopened after,
     *                             or a refused price review); null otherwise
     */
    public record QuoteFacts(QuoteStatus status, boolean priceReviewPending, Instant reviewSubmittedAt,
                             Instant reviewDueAt, boolean reviewApproved, Instant sentAt, Instant respondedAt,
                             Instant backToDraftAt) {

        public QuoteFacts {
            Objects.requireNonNull(status, "status");
        }

        /** Sent and not being revised: every step up to sending is behind it. */
        boolean pastSending() {
            return SENT_OR_LATER.contains(status);
        }
    }

    /**
     * One step.
     *
     * @param done    designs (SKUs) past this step, for the three per-design steps; null otherwise
     * @param total   designs on the request, for the same steps; null otherwise
     * @param outcome the customer's answer, on the answer step once answered; null otherwise
     */
    public record Step(StepKey key, State state, HolderRole holder, Instant since, boolean overdue, Integer done,
                       Integer total, Outcome outcome) {
    }

    /** One of the customer's steps; {@code phase} only on PREPARING_QUOTE while it is CURRENT. */
    public record CustomerStep(CustomerStepKey key, State state, HolderRole holder, Phase phase, Instant since,
                               boolean overdue, Integer done, Integer total, Outcome outcome) {
    }

    private static final Set<QuoteStatus> SENT_OR_LATER = Set.of(QuoteStatus.SENT, QuoteStatus.EXPIRED,
            QuoteStatus.CHANGES_REQUESTED, QuoteStatus.ACCEPTED, QuoteStatus.CONVERTED);

    private final List<Step> steps;

    private QuoteRequestProgress(List<Step> steps) {
        this.steps = List.copyOf(steps);
    }

    /**
     * @param requestOpen    the request still waits for an answer (OPEN); a request closed with no live quote has
     *                       nothing more to do after costing
     * @param costingDoneAt  when the last SKU got the cost sheet that prices it (its entry); null when unknown
     * @param quote          the live quote that answers it; null when none, or the one there was is cancelled
     */
    public static QuoteRequestProgress of(Collection<Line> allLines, boolean requestOpen, Instant costingDoneAt,
                                          QuoteFacts quote, Instant now) {
        Objects.requireNonNull(now, "now");
        List<Line> lines = allLines.stream().filter(line -> !line.is("ARCHIVED")).toList();
        QuoteFacts live = quote == null || quote.status() == QuoteStatus.CANCELLED ? null : quote;
        boolean sent = live != null && live.pastSending();
        int total = lines.size();
        List<Step> steps = new ArrayList<>(7);

        // 1. Sales look at each design first (design-3d-print plan §11.2).
        int passedSales = count(lines, l -> l.is("PENDING_REVIEW") || l.approved());
        if (sent || total > 0 && passedSales == total) {
            steps.add(perDesign(StepKey.SALES_REVIEW, State.DONE, HolderRole.SALES, null, total, total));
        } else if (lines.stream().anyMatch(l -> l.is("SALES_REVIEW"))) {
            steps.add(perDesign(StepKey.SALES_REVIEW, State.CURRENT, HolderRole.SALES,
                    earliest(lines, l -> l.is("SALES_REVIEW"), Line::statusSince), passedSales, total));
        } else if (lines.stream().anyMatch(l -> l.is("DRAFT"))) {
            steps.add(perDesign(StepKey.SALES_REVIEW, State.CURRENT, HolderRole.CUSTOMER,
                    earliest(lines, l -> l.is("DRAFT"), Line::statusSince), passedSales, total));
        } else {
            steps.add(perDesign(StepKey.SALES_REVIEW, State.TODO, HolderRole.SALES, null, passedSales, total));
        }

        // 2. The coordinator's technical review.
        int approved = count(lines, Line::approved);
        if (sent || total > 0 && approved == total) {
            steps.add(perDesign(StepKey.TECHNICAL_REVIEW, State.DONE, HolderRole.PRODUCTION_COORDINATOR, null, total,
                    total));
        } else if (lines.stream().anyMatch(l -> l.is("PENDING_REVIEW"))) {
            steps.add(perDesign(StepKey.TECHNICAL_REVIEW, State.CURRENT, HolderRole.PRODUCTION_COORDINATOR,
                    earliest(lines, l -> l.is("PENDING_REVIEW"), Line::statusSince), approved, total));
        } else {
            steps.add(perDesign(StepKey.TECHNICAL_REVIEW, State.TODO, HolderRole.PRODUCTION_COORDINATOR, null,
                    approved, total));
        }

        // 3. The Accountant prices each approved SKU (BR-Q20), due one working day after the request opened.
        int priced = count(lines, l -> l.approved() && l.priced());
        boolean costingDone = sent || total > 0 && priced == total;
        Predicate<Line> unpriced = l -> l.approved() && !l.priced();
        if (costingDone) {
            steps.add(perDesign(StepKey.COSTING, State.DONE, HolderRole.ACCOUNTANT, null, total, total));
        } else if (lines.stream().anyMatch(unpriced.and(l -> l.costRequestOpenedAt() != null))) {
            Predicate<Line> asked = unpriced.and(l -> l.costRequestOpenedAt() != null);
            boolean late = lines.stream().filter(asked).anyMatch(l -> l.costRequestDueAt() != null
                    && !now.isBefore(l.costRequestDueAt()));
            steps.add(new Step(StepKey.COSTING, State.CURRENT, HolderRole.ACCOUNTANT,
                    earliest(lines, asked, Line::costRequestOpenedAt), late, priced, total, null));
        } else if (lines.stream().anyMatch(unpriced) && (live != null || requestOpen)) {
            // SOAT-CODE-3 #5: a SKU waits for a cost nobody asked for (Sales cancelled the request, or a count below the
            // lowest break): the Accountant's queue holds nothing, so Sales hold it - "Xin giá vốn" (LUONG 5).
            steps.add(new Step(StepKey.COSTING, State.CURRENT, HolderRole.SALES,
                    earliest(lines, unpriced, Line::statusSince), false, priced, total, null));
        } else {
            steps.add(perDesign(StepKey.COSTING, State.TODO, HolderRole.ACCOUNTANT, null, priced, total));
        }

        // 4. Sales write the quote once every SKU has its cost; 5. the Sales Manager approves prices below the floor.
        boolean reviewing = live != null && live.status() == QuoteStatus.DRAFT && live.priceReviewPending();
        if (sent || reviewing) {
            steps.add(single(StepKey.DRAFTING, State.DONE, HolderRole.SALES, null, false, null));
        } else if (costingDone && (live != null || requestOpen)) {
            steps.add(single(StepKey.DRAFTING, State.CURRENT, HolderRole.SALES,
                    latest(costingDoneAt, live == null ? null : live.backToDraftAt()), false, null));
        } else {
            steps.add(single(StepKey.DRAFTING, State.TODO, HolderRole.SALES, null, false, null));
        }
        if (reviewing) {
            steps.add(single(StepKey.PRICE_REVIEW, State.CURRENT, HolderRole.SALES_MANAGER, live.reviewSubmittedAt(),
                    live.reviewDueAt() != null && !now.isBefore(live.reviewDueAt()), null));
        } else if (sent) {
            steps.add(single(StepKey.PRICE_REVIEW, live.reviewApproved() ? State.DONE : State.SKIPPED,
                    HolderRole.SALES_MANAGER, null, false, null));
        } else {
            steps.add(single(StepKey.PRICE_REVIEW, State.TODO, HolderRole.SALES_MANAGER, null, false, null));
        }

        // 6. The customer has it until they answer or it expires; 7. Sales act on the answer (convert, or revise).
        QuoteStatus status = live == null ? null : live.status();
        if (status == QuoteStatus.SENT || status == QuoteStatus.EXPIRED) {
            steps.add(single(StepKey.SENT, State.CURRENT, HolderRole.CUSTOMER, live.sentAt(),
                    status == QuoteStatus.EXPIRED, null));
        } else if (sent) {
            steps.add(single(StepKey.SENT, State.DONE, HolderRole.CUSTOMER, null, false, null));
        } else {
            steps.add(single(StepKey.SENT, State.TODO, HolderRole.CUSTOMER, null, false, null));
        }
        if (status == QuoteStatus.ACCEPTED || status == QuoteStatus.CHANGES_REQUESTED) {
            steps.add(single(StepKey.CUSTOMER_ANSWER, State.CURRENT, HolderRole.SALES, live.respondedAt(), false,
                    status == QuoteStatus.ACCEPTED ? Outcome.ACCEPTED : Outcome.CHANGES_REQUESTED));
        } else if (status == QuoteStatus.CONVERTED) {
            steps.add(single(StepKey.CUSTOMER_ANSWER, State.DONE, HolderRole.SALES, null, false, Outcome.ACCEPTED));
        } else {
            steps.add(single(StepKey.CUSTOMER_ANSWER, State.TODO, HolderRole.SALES, null, false, null));
        }
        return new QuoteRequestProgress(steps);
    }

    /** The seven steps, in order. */
    public List<Step> steps() {
        return steps;
    }

    public Step step(StepKey key) {
        return steps.stream().filter(s -> s.key() == key).findFirst().orElseThrow();
    }

    /**
     * The customer's five steps: costing, drafting and the price review are one, and no step names the Accountant or
     * the Sales Manager.
     */
    public List<CustomerStep> forCustomer() {
        Step sales = step(StepKey.SALES_REVIEW);
        Step technical = step(StepKey.TECHNICAL_REVIEW);
        Step costing = step(StepKey.COSTING);
        Step drafting = step(StepKey.DRAFTING);
        Step review = step(StepKey.PRICE_REVIEW);
        Step sent = step(StepKey.SENT);
        Step answer = step(StepKey.CUSTOMER_ANSWER);
        List<CustomerStep> out = new ArrayList<>(5);
        out.add(customer(CustomerStepKey.SALES_REVIEW, sales, sales.holder()));
        out.add(customer(CustomerStepKey.TECHNICAL_REVIEW, technical, technical.holder()));

        Step current = costing.state() == State.CURRENT ? costing
                : review.state() == State.CURRENT ? review
                : drafting.state() == State.CURRENT ? drafting : null;
        if (current != null) {
            Phase phase = current == drafting ? Phase.DRAFTING : Phase.PRICING;
            // Never overdue for the customer: a late cost or price review is the company's to chase - the customer
            // reads "Đang tính giá" only (LUONG 5, "Kế toán trễ hạn").
            out.add(new CustomerStep(CustomerStepKey.PREPARING_QUOTE, State.CURRENT, HolderRole.SALES, phase,
                    current.since(), false, costing.done(), costing.total(), null));
        } else {
            boolean done = finished(costing) && finished(drafting) && finished(review);
            out.add(new CustomerStep(CustomerStepKey.PREPARING_QUOTE, done ? State.DONE : State.TODO,
                    HolderRole.SALES, null, null, false, costing.done(), costing.total(), null));
        }
        out.add(customer(CustomerStepKey.SENT, sent, sent.holder()));
        out.add(customer(CustomerStepKey.CUSTOMER_ANSWER, answer, answer.holder()));
        return out;
    }

    private static boolean finished(Step step) {
        return step.state() == State.DONE || step.state() == State.SKIPPED;
    }

    private static CustomerStep customer(CustomerStepKey key, Step step, HolderRole holder) {
        return new CustomerStep(key, step.state(), holder, null, step.since(), step.overdue(), step.done(),
                step.total(), step.outcome());
    }

    private static Step perDesign(StepKey key, State state, HolderRole holder, Instant since, int done, int total) {
        return new Step(key, state, holder, since, false, done, total, null);
    }

    private static Step single(StepKey key, State state, HolderRole holder, Instant since, boolean overdue,
                               Outcome outcome) {
        return new Step(key, state, holder, since, overdue, null, null, outcome);
    }

    private static int count(List<Line> lines, Predicate<Line> which) {
        return (int) lines.stream().filter(which).count();
    }

    private static Instant earliest(List<Line> lines, Predicate<Line> which,
                                    java.util.function.Function<Line, Instant> time) {
        return lines.stream().filter(which).map(time).filter(Objects::nonNull).min(Instant::compareTo).orElse(null);
    }

    private static Instant latest(Instant a, Instant b) {
        if (a == null) {
            return b;
        }
        return b == null || a.isAfter(b) ? a : b;
    }
}
