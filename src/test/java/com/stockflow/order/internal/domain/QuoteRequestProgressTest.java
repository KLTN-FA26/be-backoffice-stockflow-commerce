package com.stockflow.order.internal.domain;

import com.stockflow.order.internal.domain.QuoteRequestProgress.CustomerStep;
import com.stockflow.order.internal.domain.QuoteRequestProgress.CustomerStepKey;
import com.stockflow.order.internal.domain.QuoteRequestProgress.HolderRole;
import com.stockflow.order.internal.domain.QuoteRequestProgress.Line;
import com.stockflow.order.internal.domain.QuoteRequestProgress.Outcome;
import com.stockflow.order.internal.domain.QuoteRequestProgress.Phase;
import com.stockflow.order.internal.domain.QuoteRequestProgress.PricingFacts;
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

/**
 * The nine steps of a quote request's progress and the customer's five (B4.1; KE-HOACH 8.1; HOP-DONG-API §7, quote
 * rework 18/12): Sales confirm a pricing request, the coordinator routes it, the Accountant costs it, Sales draw the
 * quote from it.
 */
class QuoteRequestProgressTest {

    private static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");
    private static final Instant H1 = NOW.minus(Duration.ofHours(1));
    private static final Instant H3 = NOW.minus(Duration.ofHours(3));
    private static final Instant H5 = NOW.minus(Duration.ofHours(5));
    private static final Instant D2 = NOW.minus(Duration.ofDays(2));

    private static Line approved() {
        return new Line("APPROVED", D2);
    }

    private static PricingFacts awaitingRoute(Instant routeDue) {
        return new PricingFacts("AWAITING_ROUTE", H5, routeDue, null, null, null, null);
    }

    private static PricingFacts awaitingCost(Instant costDue) {
        return new PricingFacts("AWAITING_COST", H5, H3, H3, costDue, null, null);
    }

    private static PricingFacts costed() {
        return new PricingFacts("COSTED", H5, H3, H3, H1, H1, null);
    }

    private static QuoteFacts quote(QuoteStatus status) {
        return new QuoteFacts(status, false, null, null, false, status == QuoteStatus.DRAFT ? null : H5, null, null);
    }

    private static Map<StepKey, State> states(QuoteRequestProgress progress) {
        return progress.steps().stream().collect(Collectors.toMap(Step::key, Step::state));
    }

    @Test
    @DisplayName("Nine steps in order, each with its holder, whatever the request")
    void nineSteps() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approved()), true, null, null, NOW);
        assertThat(progress.steps()).extracting(Step::key).containsExactly(StepKey.values());
        assertThat(progress.steps()).extracting(Step::holder).containsExactly(HolderRole.SALES,
                HolderRole.PRODUCTION_COORDINATOR, HolderRole.SALES, HolderRole.PRODUCTION_COORDINATOR,
                HolderRole.ACCOUNTANT, HolderRole.SALES, HolderRole.SALES_MANAGER, HolderRole.CUSTOMER,
                HolderRole.SALES);
    }

    @Test
    @DisplayName("Designs with Sales and the coordinator: the per-design steps count them; nothing later runs")
    void designSteps() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approved(), new Line("SALES_REVIEW", H5),
                new Line("PENDING_REVIEW", H1), new Line("ARCHIVED", D2)), true, null, null, NOW);
        assertThat(progress.step(StepKey.SALES_REVIEW)).satisfies(s -> {
            assertThat(s.state()).isEqualTo(State.CURRENT);
            assertThat(s.since()).isEqualTo(H5);
            assertThat(s.done()).isEqualTo(2);
            assertThat(s.total()).as("an archived line is not counted").isEqualTo(3);
        });
        assertThat(progress.step(StepKey.TECHNICAL_REVIEW).state()).isEqualTo(State.CURRENT);
        assertThat(states(progress)).containsEntry(StepKey.SALES_CONFIRM, State.TODO)
                .containsEntry(StepKey.ROUTING, State.TODO).containsEntry(StepKey.DRAFTING, State.TODO);

        Step back = QuoteRequestProgress.of(List.of(approved(), new Line("DRAFT", H1)), true, null, null, NOW)
                .step(StepKey.SALES_REVIEW);
        assertThat(back.holder()).as("a design back with the customer").isEqualTo(HolderRole.CUSTOMER);
        assertThat(back.since()).isEqualTo(H1);
    }

    @Test
    @DisplayName("Every design approved and the request open: Sales confirm it, since the last approval; a closed "
            + "request with nothing confirmed waits for nobody")
    void salesConfirm() {
        QuoteRequestProgress open = QuoteRequestProgress.of(List.of(new Line("APPROVED", D2),
                new Line("APPROVED", H5)), true, null, null, NOW);
        assertThat(open.step(StepKey.SALES_CONFIRM)).satisfies(s -> {
            assertThat(s.state()).isEqualTo(State.CURRENT);
            assertThat(s.holder()).isEqualTo(HolderRole.SALES);
            assertThat(s.since()).isEqualTo(H5);
        });
        assertThat(QuoteRequestProgress.of(List.of(approved()), false, null, null, NOW).step(StepKey.SALES_CONFIRM)
                .state()).isEqualTo(State.TODO);
    }

    @Test
    @DisplayName("Confirmed: the designs and the confirmation done, the routing the coordinator's since the "
            + "confirmation, overdue past its due time")
    void routing() {
        QuoteRequestProgress onTime = QuoteRequestProgress.of(List.of(approved()), false,
                awaitingRoute(NOW.plusSeconds(60)), null, NOW);
        assertThat(states(onTime)).containsEntry(StepKey.SALES_REVIEW, State.DONE)
                .containsEntry(StepKey.TECHNICAL_REVIEW, State.DONE).containsEntry(StepKey.SALES_CONFIRM, State.DONE)
                .containsEntry(StepKey.COSTING, State.TODO);
        assertThat(onTime.step(StepKey.ROUTING)).satisfies(s -> {
            assertThat(s.state()).isEqualTo(State.CURRENT);
            assertThat(s.since()).isEqualTo(H5);
            assertThat(s.overdue()).isFalse();
        });
        assertThat(QuoteRequestProgress.of(List.of(approved()), false, awaitingRoute(NOW), null, NOW)
                .step(StepKey.ROUTING).overdue()).isTrue();
    }

    @Test
    @DisplayName("Routed: the costing the Accountant's since the route was locked, overdue past its due time")
    void costing() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approved()), false,
                awaitingCost(NOW.minusSeconds(1)), null, NOW);
        assertThat(progress.step(StepKey.ROUTING).state()).isEqualTo(State.DONE);
        assertThat(progress.step(StepKey.COSTING)).satisfies(s -> {
            assertThat(s.state()).isEqualTo(State.CURRENT);
            assertThat(s.holder()).isEqualTo(HolderRole.ACCOUNTANT);
            assertThat(s.since()).isEqualTo(H3);
            assertThat(s.overdue()).isTrue();
        });
        assertThat(progress.step(StepKey.DRAFTING).state()).isEqualTo(State.TODO);
    }

    @Test
    @DisplayName("Costed and no quote yet: drafting is Sales' since the costs; a draft drawn keeps it current")
    void drafting() {
        QuoteRequestProgress costedOnly = QuoteRequestProgress.of(List.of(approved()), false, costed(), null, NOW);
        assertThat(costedOnly.step(StepKey.COSTING).state()).isEqualTo(State.DONE);
        assertThat(costedOnly.step(StepKey.DRAFTING)).satisfies(s -> {
            assertThat(s.state()).isEqualTo(State.CURRENT);
            assertThat(s.since()).isEqualTo(H1);
        });
        PricingFacts quoted = new PricingFacts("QUOTED", H5, H3, H3, H1, H1, null);
        assertThat(QuoteRequestProgress.of(List.of(approved()), false, quoted, quote(QuoteStatus.DRAFT), NOW)
                .step(StepKey.DRAFTING).state()).isEqualTo(State.CURRENT);
    }

    @Test
    @DisplayName("Returned to Sales: the confirmation is current again since the return, routing and costing wait")
    void returned() {
        PricingFacts back = new PricingFacts("RETURNED", H5, H3, null, null, null, H1);
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approved()), false, back, null, NOW);
        assertThat(progress.step(StepKey.SALES_CONFIRM)).satisfies(s -> {
            assertThat(s.state()).isEqualTo(State.CURRENT);
            assertThat(s.since()).isEqualTo(H1);
        });
        assertThat(states(progress)).containsEntry(StepKey.ROUTING, State.TODO).containsEntry(StepKey.COSTING,
                State.TODO);
    }

    @Test
    @DisplayName("A cancelled pricing request on an open request: back to confirming")
    void cancelled() {
        PricingFacts cancelled = new PricingFacts("CANCELLED", H5, H3, null, null, null, null);
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approved()), true, cancelled, null, NOW);
        assertThat(progress.step(StepKey.SALES_CONFIRM).state()).isEqualTo(State.CURRENT);
        assertThat(progress.step(StepKey.ROUTING).state()).isEqualTo(State.TODO);
    }

    @Test
    @DisplayName("A quote of before the rework, with no pricing request: confirmation, routing and costing done")
    void legacyQuote() {
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approved()), false, null,
                quote(QuoteStatus.DRAFT), NOW);
        assertThat(states(progress)).containsEntry(StepKey.SALES_CONFIRM, State.DONE)
                .containsEntry(StepKey.ROUTING, State.DONE).containsEntry(StepKey.COSTING, State.DONE)
                .containsEntry(StepKey.DRAFTING, State.CURRENT);
    }

    @Test
    @DisplayName("Prices below the floor: drafting done, the price review the Sales Manager's, overdue past its due")
    void priceReview() {
        QuoteFacts pending = new QuoteFacts(QuoteStatus.DRAFT, true, H5, H1, false, null, null, null);
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approved()), false, costed(), pending, NOW);
        assertThat(progress.step(StepKey.DRAFTING).state()).isEqualTo(State.DONE);
        assertThat(progress.step(StepKey.PRICE_REVIEW)).satisfies(s -> {
            assertThat(s.state()).isEqualTo(State.CURRENT);
            assertThat(s.since()).isEqualTo(H5);
            assertThat(s.overdue()).isTrue();
        });
    }

    @Test
    @DisplayName("Sent: everything before it done, the review SKIPPED when it was not needed; expired is overdue; the "
            + "customer's answer is Sales' with its outcome; converted, done")
    void sentAndAnswered() {
        QuoteRequestProgress sent = QuoteRequestProgress.of(List.of(approved()), false, costed(),
                quote(QuoteStatus.SENT), NOW);
        assertThat(states(sent)).containsEntry(StepKey.DRAFTING, State.DONE)
                .containsEntry(StepKey.PRICE_REVIEW, State.SKIPPED).containsEntry(StepKey.SENT, State.CURRENT)
                .containsEntry(StepKey.CUSTOMER_ANSWER, State.TODO);
        assertThat(QuoteRequestProgress.of(List.of(approved()), false, costed(), quote(QuoteStatus.EXPIRED), NOW)
                .step(StepKey.SENT).overdue()).isTrue();

        QuoteFacts accepted = new QuoteFacts(QuoteStatus.ACCEPTED, false, null, null, true, D2, H1, null);
        QuoteRequestProgress answered = QuoteRequestProgress.of(List.of(approved()), false, costed(), accepted, NOW);
        assertThat(answered.step(StepKey.PRICE_REVIEW).state()).isEqualTo(State.DONE);
        assertThat(answered.step(StepKey.CUSTOMER_ANSWER)).satisfies(s -> {
            assertThat(s.state()).isEqualTo(State.CURRENT);
            assertThat(s.since()).isEqualTo(H1);
            assertThat(s.outcome()).isEqualTo(Outcome.ACCEPTED);
        });
        QuoteFacts converted = new QuoteFacts(QuoteStatus.CONVERTED, false, null, null, false, D2, H1, null);
        assertThat(QuoteRequestProgress.of(List.of(approved()), false, costed(), converted, NOW)
                .step(StepKey.CUSTOMER_ANSWER).state()).isEqualTo(State.DONE);
    }

    @Test
    @DisplayName("Reopened after the customer asked for changes: drafting again since the answer")
    void reopened() {
        Instant answeredAt = NOW.minusSeconds(60);
        QuoteFacts revising = new QuoteFacts(QuoteStatus.DRAFT, false, null, null, false, D2, answeredAt, answeredAt);
        QuoteRequestProgress progress = QuoteRequestProgress.of(List.of(approved()), false, costed(), revising, NOW);
        assertThat(progress.step(StepKey.DRAFTING).since()).isEqualTo(answeredAt);
        assertThat(states(progress)).containsEntry(StepKey.SENT, State.TODO);
    }

    @Test
    @DisplayName("The customer's five steps: CONFIRMING while Sales confirm, PRICING while routed, costed or a price "
            + "approval is awaited, DRAFTING while Sales write; never overdue; no Accountant, no Sales Manager")
    void customerVersion() {
        List<CustomerStep> confirming = QuoteRequestProgress.of(List.of(approved()), true, null, null, NOW)
                .forCustomer();
        assertThat(confirming).extracting(CustomerStep::key).containsExactly(CustomerStepKey.values());
        assertThat(confirming.get(2).phase()).isEqualTo(Phase.CONFIRMING);

        List<CustomerStep> routing = QuoteRequestProgress.of(List.of(approved()), false, awaitingRoute(NOW), null,
                NOW).forCustomer();
        assertThat(routing.get(2)).satisfies(p -> {
            assertThat(p.phase()).isEqualTo(Phase.PRICING);
            assertThat(p.holder()).isEqualTo(HolderRole.SALES);
            assertThat(p.overdue()).as("late inside the company is not the customer's to read").isFalse();
            assertThat(p.done()).isNull();
        });
        assertThat(QuoteRequestProgress.of(List.of(approved()), false, awaitingCost(NOW), null, NOW).forCustomer()
                .get(2).phase()).isEqualTo(Phase.PRICING);
        QuoteFacts pending = new QuoteFacts(QuoteStatus.DRAFT, true, H1, NOW.plusSeconds(600), false, null, null, null);
        assertThat(QuoteRequestProgress.of(List.of(approved()), false, costed(), pending, NOW).forCustomer().get(2)
                .phase()).as("a price approval reads as pricing").isEqualTo(Phase.PRICING);
        List<CustomerStep> drafting = QuoteRequestProgress.of(List.of(approved()), false, costed(), null, NOW)
                .forCustomer();
        assertThat(drafting.get(2).phase()).isEqualTo(Phase.DRAFTING);

        List<CustomerStep> sent = QuoteRequestProgress.of(List.of(approved()), false, costed(),
                quote(QuoteStatus.SENT), NOW).forCustomer();
        assertThat(sent.get(2).state()).isEqualTo(State.DONE);
        assertThat(sent.get(3).holder()).isEqualTo(HolderRole.CUSTOMER);
        for (List<CustomerStep> version : List.of(confirming, routing, drafting, sent)) {
            assertThat(version).extracting(CustomerStep::holder)
                    .doesNotContain(HolderRole.ACCOUNTANT, HolderRole.SALES_MANAGER);
        }
    }
}
