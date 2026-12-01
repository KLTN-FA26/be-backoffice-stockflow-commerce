package com.stockflow.assistant.internal.service;

import com.stockflow.order.api.ContractProgress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who the contract of an order not signed yet waits on ({@link OrderBlockers#contractReasons}): read from the live
 * contract, never from the order's status, so accounting's or the Sales Manager's wait is not told to Sales as theirs.
 */
class OrderBlockersTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-11-16");

    @Test
    @DisplayName("no live contract: Sales draw one up")
    void noContract() {
        assertThat(codes(Optional.empty())).containsExactly("CONTRACT_NOT_DRAWN_UP");
    }

    @Test
    @DisplayName("a draft nothing waits on: Sales send it")
    void plainDraft() {
        assertThat(codes(draft(false, null, "NONE"))).containsExactly("CONTRACT_NOT_SENT");
        assertThat(codes(draft(false, "APPROVED", "APPROVED"))).containsExactly("CONTRACT_NOT_SENT");
        assertThat(codes(draft(false, "WITHDRAWN", "NONE"))).containsExactly("CONTRACT_NOT_SENT");
    }

    @Test
    @DisplayName("a draft waiting for accounting's credit decision says so, whatever else it carries")
    void creditReviewPending() {
        assertThat(codes(draft(true, "PENDING", "NONE"))).containsExactly("CONTRACT_CREDIT_REVIEW_PENDING");
        assertThat(codes(draft(true, "PENDING", "APPROVED"))).containsExactly("CONTRACT_CREDIT_REVIEW_PENDING");
    }

    @Test
    @DisplayName("a draft whose terms wait for the Sales Manager says so, even after an earlier credit refusal")
    void termsReviewPending() {
        assertThat(codes(draft(false, null, "PENDING"))).containsExactly("CONTRACT_TERMS_REVIEW_PENDING");
        assertThat(codes(draft(false, "REJECTED", "PENDING"))).containsExactly("CONTRACT_TERMS_REVIEW_PENDING");
    }

    @Test
    @DisplayName("refusals are Sales' to answer, both given when both stand")
    void refusals() {
        assertThat(codes(draft(false, "REJECTED", "NONE"))).containsExactly("CONTRACT_CREDIT_REJECTED");
        assertThat(codes(draft(false, null, "REJECTED"))).containsExactly("CONTRACT_TERMS_REJECTED");
        assertThat(codes(draft(false, "REJECTED", "REJECTED")))
                .containsExactly("CONTRACT_TERMS_REJECTED", "CONTRACT_CREDIT_REJECTED");
    }

    @Test
    @DisplayName("a sent contract waits on the customer until the day to sign by has passed, then on Sales")
    void sent() {
        List<OrderBlockers.Blocker> waiting = OrderBlockers.contractReasons(sent(TODAY), TODAY);
        assertThat(waiting).extracting(OrderBlockers.Blocker::code)
                .containsExactly("CONTRACT_AWAITING_CUSTOMER_SIGNATURE");
        assertThat(waiting.getFirst().signBy()).isEqualTo(TODAY);

        assertThat(codes(sent(null))).containsExactly("CONTRACT_AWAITING_CUSTOMER_SIGNATURE");

        List<OrderBlockers.Blocker> passed = OrderBlockers.contractReasons(sent(TODAY.minusDays(1)), TODAY);
        assertThat(passed).extracting(OrderBlockers.Blocker::code).containsExactly("CONTRACT_SIGN_BY_PASSED");
        assertThat(passed.getFirst().signBy()).isEqualTo(TODAY.minusDays(1));
    }

    @Test
    @DisplayName("a contract the customer signed waits for the company's signature")
    void customerSigned() {
        assertThat(codes(Optional.of(new ContractProgress.Progress("CUSTOMER_SIGNED", false, null, "NONE",
                TODAY.minusDays(3))))).containsExactly("CONTRACT_AWAITING_COMPANY_SIGNATURE");
    }

    @Test
    @DisplayName("a signed contract gives no contract reason: the order moves on with it")
    void signed() {
        assertThat(codes(Optional.of(new ContractProgress.Progress("SIGNED", false, null, "NONE", null)))).isEmpty();
    }

    private static List<String> codes(Optional<ContractProgress.Progress> contract) {
        return OrderBlockers.contractReasons(contract, TODAY).stream().map(OrderBlockers.Blocker::code).toList();
    }

    private static Optional<ContractProgress.Progress> draft(boolean creditPending, String latestCredit, String terms) {
        return Optional.of(new ContractProgress.Progress("DRAFT", creditPending, latestCredit, terms, null));
    }

    private static Optional<ContractProgress.Progress> sent(LocalDate signBy) {
        return Optional.of(new ContractProgress.Progress("SENT", false, null, "NONE", signBy));
    }
}
