package com.stockflow.order.internal.domain;

import com.stockflow.order.internal.domain.QuoteRequestProgress.CustomerStep;
import com.stockflow.order.internal.domain.QuoteRequestProgress.CustomerStepKey;
import com.stockflow.order.internal.domain.QuoteRequestProgress.HolderRole;
import com.stockflow.order.internal.domain.QuoteRequestProgress.Line;
import com.stockflow.order.internal.domain.QuoteRequestProgress.Outcome;
import com.stockflow.order.internal.domain.QuoteRequestProgress.Phase;
import com.stockflow.order.internal.domain.QuoteRequestProgress.QuoteFacts;
import com.stockflow.order.internal.domain.QuoteRequestProgress.State;
import com.stockflow.order.internal.domain.QuoteRequestProgress.Step;
import com.stockflow.order.internal.domain.QuoteRequestProgress.StepKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The seven steps of a quote request's progress and the customer's five (B4.1; KE-HOACH 8.1). */
class QuoteRequestProgressTest {

    private static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");
    private static final Instant H1 = NOW.minus(Duration.ofHours(1));
    private static final Instant H5 = NOW.minus(Duration.ofHours(5));
    private static final Instant D2 = NOW.minus(Duration.ofDays(2));

    private static Line approvedPriced() {
        return new Line("APPROVED", D2, true, null, null);
    }

    private static Line approvedWaiting(Instant opened, Instant due) {
        return new Line("APPROVED", D2, false, opened, due);
    }

    private static QuoteFacts quote(QuoteStatus status) {
        return new QuoteFacts(status, false, null, null, false, status == QuoteStatus.DRAFT ? null : H5, null, null);
    }

    private static Map<StepKey, State> states(QuoteRequestProgress progress) {
        return progress.steps().stream().collect(Collectors.toMap(Step::key, Step::state));
    }

    @Test
    @DisplayName("Seven steps in order, each with its holder, whatever the request")
    void sevenStepsWithHolders() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approvedPriced()), true, D2, null, NOW);
        assertThat(progress.steps()).extracting(Step::key).containsExactly(StepKey.values());
        assertThat(progress.steps()).extracting(Step::holder).containsExactly(HolderRole.SALES,
                HolderRole.PRODUCTION_COORDINATOR, HolderRole.ACCOUNTANT, HolderRole.SALES, HolderRole.SALES_MANAGER,
                HolderRole.CUSTOMER, HolderRole.SALES);
    }

    @Test
    @DisplayName("A design with Sales: step 1 current since the earliest submission, 1/3 past it; nothing later runs")
    void designWithSales() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approvedPriced(),
                new Line("SALES_REVIEW", H5, false, null, null), new Line("SALES_REVIEW", H1, false, null, null)),
                true, null, null, NOW);
        Step sales = progress.step(StepKey.SALES_REVIEW);
        assertThat(sales.state()).isEqualTo(State.CURRENT);
        assertThat(sales.holder()).isEqualTo(HolderRole.SALES);
        assertThat(sales.since()).isEqualTo(H5);
        assertThat(sales.done()).isEqualTo(1);
        assertThat(sales.total()).isEqualTo(3);
        assertThat(progress.step(StepKey.TECHNICAL_REVIEW).state()).isEqualTo(State.TODO);
        assertThat(progress.step(StepKey.COSTING)).satisfies(c -> {
            assertThat(c.state()).isEqualTo(State.TODO);
            assertThat(c.done()).isEqualTo(1);
            assertThat(c.total()).isEqualTo(3);
        });
        assertThat(progress.step(StepKey.DRAFTING).state()).isEqualTo(State.TODO);
    }

    @Test
    @DisplayName("A design returned to the customer: step 1 is held by the customer since the return")
    void designBackWithTheCustomer() {
        Step sales = QuoteRequestProgress.of(List.of(approvedPriced(), new Line("DRAFT", H1, false, null, null)), true,
                null, null, NOW).step(StepKey.SALES_REVIEW);
        assertThat(sales.state()).isEqualTo(State.CURRENT);
        assertThat(sales.holder()).isEqualTo(HolderRole.CUSTOMER);
        assertThat(sales.since()).isEqualTo(H1);
    }

    @Test
    @DisplayName("A design with the coordinator: step 1 done, step 2 current since it was forwarded; an archived line "
            + "is not counted")
    void designWithTheCoordinator() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approvedPriced(),
                new Line("PENDING_REVIEW", H1, false, null, null), new Line("ARCHIVED", D2, false, null, null)), true,
                null, null, NOW);
        assertThat(progress.step(StepKey.SALES_REVIEW).state()).isEqualTo(State.DONE);
        Step technical = progress.step(StepKey.TECHNICAL_REVIEW);
        assertThat(technical.state()).isEqualTo(State.CURRENT);
        assertThat(technical.since()).isEqualTo(H1);
        assertThat(technical.done()).isEqualTo(1);
        assertThat(technical.total()).isEqualTo(2);
        assertThat(progress.step(StepKey.SALES_REVIEW).since()).as("since only on a CURRENT step").isNull();
    }

    @Test
    @DisplayName("Costing: current with the Accountant since the earliest open request, overdue once one is past due "
            + "(at the due time itself too), 1/2 priced")
    void costing() {
        Step onTime = QuoteRequestProgress.of(List.of(approvedPriced(), approvedWaiting(H5, NOW.plusSeconds(60))), true,
                D2, null, NOW).step(StepKey.COSTING);
        assertThat(onTime.state()).isEqualTo(State.CURRENT);
        assertThat(onTime.holder()).isEqualTo(HolderRole.ACCOUNTANT);
        assertThat(onTime.since()).isEqualTo(H5);
        assertThat(onTime.overdue()).isFalse();
        assertThat(onTime.done()).isEqualTo(1);
        assertThat(onTime.total()).isEqualTo(2);

        assertThat(QuoteRequestProgress.of(List.of(approvedWaiting(H5, NOW), approvedWaiting(H1, NOW.plusSeconds(60))),
                true, null, null, NOW).step(StepKey.COSTING).overdue()).isTrue();
    }

    @Test
    @DisplayName("SOAT-CODE-3 #5: an unpriced SKU with no open request is Sales' to ask for, since its approval; with "
            + "neither a live quote nor an open quote request nobody holds costing")
    void costingNobodyAskedFor() {
        Step notAsked = QuoteRequestProgress.of(List.of(approvedPriced(), approvedWaiting(null, null)), true, D2, null,
                NOW).step(StepKey.COSTING);
        assertThat(notAsked.state()).isEqualTo(State.CURRENT);
        assertThat(notAsked.holder()).as("the Accountant's queue holds nothing").isEqualTo(HolderRole.SALES);
        assertThat(notAsked.since()).isEqualTo(D2);
        assertThat(notAsked.overdue()).isFalse();
        assertThat(notAsked.done()).isEqualTo(1);

        assertThat(QuoteRequestProgress.of(List.of(approvedWaiting(null, null)), false, null, quote(QuoteStatus.DRAFT),
                NOW).step(StepKey.COSTING).holder()).as("a live draft still needs it").isEqualTo(HolderRole.SALES);
        Step closed = QuoteRequestProgress.of(List.of(approvedWaiting(null, null)), false, null, null, NOW)
                .step(StepKey.COSTING);
        assertThat(closed.state()).as("closed with no quote: nothing more to do").isEqualTo(State.TODO);
        assertThat(QuoteRequestProgress.of(List.of(approvedWaiting(null, null)), false, null,
                quote(QuoteStatus.CANCELLED), NOW).step(StepKey.COSTING).state()).isEqualTo(State.TODO);

        Step mixed = QuoteRequestProgress.of(List.of(approvedWaiting(null, null), approvedWaiting(H1, NOW)), true,
                null, null, NOW).step(StepKey.COSTING);
        assertThat(mixed.holder()).as("one SKU in the queue: the Accountant's").isEqualTo(HolderRole.ACCOUNTANT);
        assertThat(mixed.since()).isEqualTo(H1);
        assertThat(mixed.overdue()).isTrue();
    }

    @Test
    @DisplayName("Every SKU priced and no quote yet: drafting is Sales', since the last sheet; a request closed without "
            + "a quote has nothing to draft")
    void draftingAfterCosting() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approvedPriced(), approvedPriced()), true, H5,
                null, NOW);
        assertThat(progress.step(StepKey.COSTING).state()).isEqualTo(State.DONE);
        assertThat(progress.step(StepKey.DRAFTING)).satisfies(d -> {
            assertThat(d.state()).isEqualTo(State.CURRENT);
            assertThat(d.holder()).isEqualTo(HolderRole.SALES);
            assertThat(d.since()).isEqualTo(H5);
        });
        assertThat(QuoteRequestProgress.of(List.of(approvedPriced()), false, H5, null, NOW).step(StepKey.DRAFTING)
                .state()).isEqualTo(State.TODO);
        assertThat(QuoteRequestProgress.of(List.of(approvedPriced()), false, H5, quote(QuoteStatus.CANCELLED), NOW)
                .step(StepKey.DRAFTING).state()).as("a cancelled quote answers nothing").isEqualTo(State.TODO);
    }

    @Test
    @DisplayName("A draft drawn while a SKU still waits for its cost: costing stays current and drafting waits for it")
    void draftDrawnBeforeEveryCost() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approvedPriced(),
                approvedWaiting(H5, NOW.plusSeconds(60))), false, D2, quote(QuoteStatus.DRAFT), NOW);
        assertThat(states(progress)).containsEntry(StepKey.COSTING, State.CURRENT)
                .containsEntry(StepKey.DRAFTING, State.TODO);
    }

    @Test
    @DisplayName("Prices below the floor: drafting done, the price review current with the Sales Manager, overdue past "
            + "its due time")
    void priceReview() {
        QuoteFacts pending = new QuoteFacts(QuoteStatus.DRAFT, true, H5, H1, false, null, null, null);
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approvedPriced()), false, D2, pending, NOW);
        assertThat(progress.step(StepKey.DRAFTING).state()).isEqualTo(State.DONE);
        assertThat(progress.step(StepKey.PRICE_REVIEW)).satisfies(r -> {
            assertThat(r.state()).isEqualTo(State.CURRENT);
            assertThat(r.holder()).isEqualTo(HolderRole.SALES_MANAGER);
            assertThat(r.since()).isEqualTo(H5);
            assertThat(r.overdue()).isTrue();
        });
        assertThat(progress.step(StepKey.SENT).state()).isEqualTo(State.TODO);
    }

    @Test
    @DisplayName("Sent: everything before it done (an expired sheet does not move it back), the review SKIPPED when it "
            + "was not needed and DONE when approved, the customer holds it since the sending, overdue once expired")
    void sent() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approvedWaiting(null, null)), false, D2,
                quote(QuoteStatus.SENT), NOW);
        assertThat(states(progress)).containsEntry(StepKey.SALES_REVIEW, State.DONE)
                .containsEntry(StepKey.TECHNICAL_REVIEW, State.DONE).containsEntry(StepKey.COSTING, State.DONE)
                .containsEntry(StepKey.DRAFTING, State.DONE).containsEntry(StepKey.PRICE_REVIEW, State.SKIPPED)
                .containsEntry(StepKey.SENT, State.CURRENT).containsEntry(StepKey.CUSTOMER_ANSWER, State.TODO);
        assertThat(progress.step(StepKey.COSTING).done()).isEqualTo(1);
        assertThat(progress.step(StepKey.SENT)).satisfies(s -> {
            assertThat(s.since()).isEqualTo(H5);
            assertThat(s.overdue()).isFalse();
            assertThat(s.holder()).isEqualTo(HolderRole.CUSTOMER);
        });
        QuoteFacts approvedAndExpired = new QuoteFacts(QuoteStatus.EXPIRED, false, null, null, true, H5, null, null);
        QuoteRequestProgress expired = QuoteRequestProgress.of(List.of(approvedPriced()), false, D2,
                approvedAndExpired, NOW);
        assertThat(expired.step(StepKey.PRICE_REVIEW).state()).isEqualTo(State.DONE);
        assertThat(expired.step(StepKey.SENT)).satisfies(s -> {
            assertThat(s.state()).isEqualTo(State.CURRENT);
            assertThat(s.overdue()).isTrue();
        });
    }

    @Test
    @DisplayName("The customer answered: Sales hold the answer step since then, with the outcome; converted, done")
    void answered() {
        QuoteFacts accepted = new QuoteFacts(QuoteStatus.ACCEPTED, false, null, null, false, D2, H1, null);
        Step answer = QuoteRequestProgress.of(List.of(approvedPriced()), false, D2, accepted, NOW)
                .step(StepKey.CUSTOMER_ANSWER);
        assertThat(answer.state()).isEqualTo(State.CURRENT);
        assertThat(answer.holder()).isEqualTo(HolderRole.SALES);
        assertThat(answer.since()).isEqualTo(H1);
        assertThat(answer.outcome()).isEqualTo(Outcome.ACCEPTED);

        QuoteFacts changes = new QuoteFacts(QuoteStatus.CHANGES_REQUESTED, false, null, null, false, D2, H1, null);
        QuoteRequestProgress asked = QuoteRequestProgress.of(List.of(approvedPriced()), false, D2, changes, NOW);
        assertThat(asked.step(StepKey.SENT).state()).isEqualTo(State.DONE);
        assertThat(asked.step(StepKey.CUSTOMER_ANSWER).outcome()).isEqualTo(Outcome.CHANGES_REQUESTED);

        QuoteFacts converted = new QuoteFacts(QuoteStatus.CONVERTED, false, null, null, false, D2, H1, null);
        assertThat(QuoteRequestProgress.of(List.of(approvedPriced()), false, D2, converted, NOW)
                .step(StepKey.CUSTOMER_ANSWER)).satisfies(s -> {
                    assertThat(s.state()).isEqualTo(State.DONE);
                    assertThat(s.since()).isNull();
                });
    }

    @Test
    @DisplayName("Reopened after the customer asked for changes: drafting again since the answer, sent and answer back "
            + "to TODO")
    void reopened() {
        QuoteFacts revising = new QuoteFacts(QuoteStatus.DRAFT, false, null, null, false, D2, H1, H1);
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approvedPriced()), false, D2, revising, NOW);
        assertThat(progress.step(StepKey.DRAFTING)).satisfies(d -> {
            assertThat(d.state()).isEqualTo(State.CURRENT);
            assertThat(d.since()).isEqualTo(H1);
        });
        assertThat(states(progress)).containsEntry(StepKey.SENT, State.TODO)
                .containsEntry(StepKey.CUSTOMER_ANSWER, State.TODO);
    }

    @Test
    @DisplayName("The customer's five steps: costing, drafting and the price review folded into one, PRICING while a "
            + "cost or a price approval is awaited, DRAFTING while Sales write; no Accountant, no Sales Manager")
    void customerVersion() {
        List<CustomerStep> costing = QuoteRequestProgress.of(List.of(approvedPriced(),
                approvedWaiting(H5, NOW.minusSeconds(1))), true, D2, null, NOW).forCustomer();
        assertThat(costing).extracting(CustomerStep::key).containsExactly(CustomerStepKey.values());
        assertThat(costing.get(2)).satisfies(p -> {
            assertThat(p.state()).isEqualTo(State.CURRENT);
            assertThat(p.phase()).isEqualTo(Phase.PRICING);
            assertThat(p.holder()).isEqualTo(HolderRole.SALES);
            assertThat(p.since()).isEqualTo(H5);
            assertThat(p.overdue()).as("late inside the company: the customer reads \"Đang tính giá\" only (LUONG 5)")
                    .isFalse();
            assertThat(p.done()).isEqualTo(1);
            assertThat(p.total()).isEqualTo(2);
        });

        CustomerStep drafting = QuoteRequestProgress.of(List.of(approvedPriced()), true, H5, null, NOW).forCustomer()
                .get(2);
        assertThat(drafting.phase()).isEqualTo(Phase.DRAFTING);
        assertThat(drafting.since()).isEqualTo(H5);

        QuoteFacts pending = new QuoteFacts(QuoteStatus.DRAFT, true, H1, NOW.plusSeconds(600), false, null, null, null);
        CustomerStep reviewing = QuoteRequestProgress.of(List.of(approvedPriced()), false, D2, pending, NOW)
                .forCustomer().get(2);
        assertThat(reviewing.phase()).as("a price approval reads as pricing").isEqualTo(Phase.PRICING);
        assertThat(reviewing.since()).isEqualTo(H1);
        QuoteFacts lateReview = new QuoteFacts(QuoteStatus.DRAFT, true, H5, H1, false, null, null, null);
        assertThat(QuoteRequestProgress.of(List.of(approvedPriced()), false, D2, lateReview, NOW).step(
                StepKey.PRICE_REVIEW).overdue()).as("staff see the review late").isTrue();
        assertThat(QuoteRequestProgress.of(List.of(approvedPriced()), false, D2, lateReview, NOW).forCustomer().get(2)
                .overdue()).as("the customer does not").isFalse();

        List<CustomerStep> sent = QuoteRequestProgress.of(List.of(approvedPriced()), false, D2,
                quote(QuoteStatus.SENT), NOW).forCustomer();
        assertThat(sent.get(2).state()).isEqualTo(State.DONE);
        assertThat(sent.get(2).phase()).isNull();
        assertThat(sent.get(3).state()).isEqualTo(State.CURRENT);
        assertThat(sent.get(3).holder()).isEqualTo(HolderRole.CUSTOMER);

        for (List<CustomerStep> version : List.of(costing, sent, List.of(drafting, reviewing))) {
            assertThat(version).extracting(CustomerStep::holder)
                    .doesNotContain(HolderRole.ACCOUNTANT, HolderRole.SALES_MANAGER);
        }
    }
}
