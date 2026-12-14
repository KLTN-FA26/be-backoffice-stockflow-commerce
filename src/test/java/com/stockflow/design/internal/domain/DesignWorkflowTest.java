package com.stockflow.design.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Every write checks the version the user saw (BR-11); who reads a design is its owner, a reviewer while it waits, and
 * the sales staff while a quote request on it is open and it waits or is approved (plan D7).
 */
class DesignWorkflowTest {

    /** The design's customer, within the reach of the Sales readers below. */
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final DesignReadRights REVIEWER = DesignReadRights.reviewerOnly();
    /** Reads quote requests, for {@link #CUSTOMER} only. */
    private static final DesignReadRights SALES = new DesignReadRights(false, true, false,
            DesignReadRights.Reach.only(Set.of(CUSTOMER)));
    private static final BooleanSupplier OPEN = () -> true;
    private static final BooleanSupplier NONE_OPEN = () -> false;
    private static final BooleanSupplier NOT_FORWARDED = () -> false;

    private static void read(UUID actor, UUID owner, DesignStatus status, boolean customerDesign,
                             DesignReadRights rights, BooleanSupplier quoteRequestOpen) {
        CustomerDesignRules.requireReader(actor, owner, CUSTOMER, status, customerDesign, rights, quoteRequestOpen,
                NOT_FORWARDED);
    }

    @Test
    void aStaleVersionIsAConflict() {
        assertThatCode(() -> DesignWorkflow.requireVersion(3, 3)).doesNotThrowAnyException();
        assertThatThrownBy(() -> DesignWorkflow.requireVersion(4, 3))
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.CONFLICT);
    }

    @Test
    void aReviewerReadsACustomersDesignWhileItWaitsForReviewAndOnceApproved() {
        UUID owner = UUID.randomUUID();
        UUID reviewer = UUID.randomUUID();

        // BR-03: pending in the queue, and approved after the decision (looked up for the production order).
        for (DesignStatus status : new DesignStatus[] {DesignStatus.PENDING_REVIEW, DesignStatus.APPROVED}) {
            assertThatCode(() -> read(reviewer, owner, status, true, REVIEWER, NONE_OPEN))
                    .doesNotThrowAnyException();
        }
        // A returned design is a draft again, its owner's alone (B40); a deleted one is nobody's.
        for (DesignStatus status : new DesignStatus[] {DesignStatus.DRAFT, DesignStatus.ARCHIVED}) {
            assertThatThrownBy(() -> read(reviewer, owner, status, true, REVIEWER, NONE_OPEN))
                    .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        // Without the right to review, or for a design staff started, nobody but the owner.
        assertThatThrownBy(() -> read(reviewer, owner, DesignStatus.PENDING_REVIEW, true, DesignReadRights.NONE, OPEN))
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> read(reviewer, owner, DesignStatus.PENDING_REVIEW, false, REVIEWER, OPEN))
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThatCode(() -> read(owner, owner, DesignStatus.APPROVED, true, DesignReadRights.NONE, NONE_OPEN))
                .doesNotThrowAnyException();
    }

    @Test
    void theSalesStaffReadADesignWhileTheyHaveAnOpenRequestOnItToAnswer() {
        UUID owner = UUID.randomUUID();
        UUID sales = UUID.randomUUID();

        for (DesignStatus status : new DesignStatus[] {DesignStatus.PENDING_REVIEW, DesignStatus.APPROVED}) {
            assertThatCode(() -> read(sales, owner, status, true, SALES, OPEN)).doesNotThrowAnyException();
            // No open request: nothing to answer, nothing to read.
            assertThatThrownBy(() -> read(sales, owner, status, true, SALES, NONE_OPEN))
                    .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        // A returned design is its owner's alone even with its request still open (B40); a deleted one is nobody's.
        for (DesignStatus status : new DesignStatus[] {DesignStatus.DRAFT, DesignStatus.ARCHIVED}) {
            assertThatThrownBy(() -> read(sales, owner, status, true, SALES, OPEN))
                    .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        // The owner and a reviewer are never asked about requests.
        BooleanSupplier never = () -> {
            throw new AssertionError("asked");
        };
        assertThatCode(() -> read(owner, owner, DesignStatus.DRAFT, true, DesignReadRights.NONE, never))
                .doesNotThrowAnyException();
        assertThatCode(() -> read(sales, owner, DesignStatus.PENDING_REVIEW, true,
                new DesignReadRights(true, true, false, DesignReadRights.Reach.only(Set.of(CUSTOMER))), never))
                .doesNotThrowAnyException();
    }

    /** Owner item 4: an open request is read through only for a customer within the reader's Sales reach. */
    @Test
    void aQuoteRequestIsReadThroughOnlyWithinTheSalesReach() {
        UUID owner = UUID.randomUUID();
        UUID sales = UUID.randomUUID();
        UUID another = UUID.randomUUID();
        // Another salesperson's customer: as if the design did not exist, request open or not - and the request is
        // never asked.
        BooleanSupplier never = () -> {
            throw new AssertionError("asked");
        };
        assertThatThrownBy(() -> CustomerDesignRules.requireReader(sales, owner, another, DesignStatus.APPROVED, true,
                SALES, never, NOT_FORWARDED)).extracting(ex -> ((BusinessException) ex).errorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
        // A Sales Manager's reach (every customer) reads it.
        DesignReadRights everyCustomer = new DesignReadRights(false, true, false,
                DesignReadRights.Reach.everyCustomer());
        assertThatCode(() -> CustomerDesignRules.requireReader(sales, owner, another, DesignStatus.APPROVED, true,
                everyCustomer, OPEN, NOT_FORWARDED)).doesNotThrowAnyException();
        // A customer with no working owner: anyone may answer it (BR-S12), though it is nobody's in the Sales queue.
        DesignReadRights unowned = new DesignReadRights(false, true, true, DesignReadRights.Reach.of(
                customer -> false, another::equals));
        assertThatCode(() -> CustomerDesignRules.requireReader(sales, owner, another, DesignStatus.APPROVED, true,
                unowned, OPEN, NOT_FORWARDED)).doesNotThrowAnyException();
        assertThatThrownBy(() -> CustomerDesignRules.requireReader(sales, owner, another, DesignStatus.SALES_REVIEW,
                true, unowned, NONE_OPEN, NOT_FORWARDED)).isInstanceOf(BusinessException.class);
        // No reach worked out (no Sales right at all): nothing beyond ownership.
        assertThatThrownBy(() -> CustomerDesignRules.requireReader(sales, owner, CUSTOMER, DesignStatus.APPROVED, true,
                new DesignReadRights(false, true, false, null), OPEN, NOT_FORWARDED))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void salesReadWithinTheirReachOnlyAndAnApprovedDesignOnlyIfTheyForwardedIt() {
        UUID owner = UUID.randomUUID();
        UUID sales = UUID.randomUUID();
        UUID theirs = UUID.randomUUID();
        UUID another = UUID.randomUUID();
        DesignReadRights inReach = new DesignReadRights(false, false, true,
                DesignReadRights.Reach.only(Set.of(theirs)));
        BooleanSupplier forwarded = () -> true;
        BooleanSupplier notForwarded = () -> false;
        for (DesignStatus status : new DesignStatus[] {DesignStatus.SALES_REVIEW, DesignStatus.PENDING_REVIEW}) {
            assertThatCode(() -> CustomerDesignRules.requireReader(sales, owner, theirs, status, true, inReach,
                    NONE_OPEN, notForwarded)).doesNotThrowAnyException();
            // F1: another salesperson's customer is answered as if the design did not exist.
            assertThatThrownBy(() -> CustomerDesignRules.requireReader(sales, owner, another, status, true, inReach,
                    NONE_OPEN, forwarded)).extracting(ex -> ((BusinessException) ex).errorCode())
                    .isEqualTo(ErrorCode.NOT_FOUND);
        }
        // F5: approved, read only when it went through the Sales step.
        assertThatCode(() -> CustomerDesignRules.requireReader(sales, owner, theirs, DesignStatus.APPROVED, true,
                inReach, NONE_OPEN, forwarded)).doesNotThrowAnyException();
        assertThatThrownBy(() -> CustomerDesignRules.requireReader(sales, owner, theirs, DesignStatus.APPROVED, true,
                inReach, NONE_OPEN, notForwarded)).isInstanceOf(BusinessException.class);
        // Never a draft, an archived design or a staff design.
        for (DesignStatus status : new DesignStatus[] {DesignStatus.DRAFT, DesignStatus.ARCHIVED}) {
            assertThatThrownBy(() -> CustomerDesignRules.requireReader(sales, owner, theirs, status, true, inReach,
                    NONE_OPEN, forwarded)).isInstanceOf(BusinessException.class);
        }
        assertThatThrownBy(() -> CustomerDesignRules.requireReader(sales, owner, theirs, DesignStatus.SALES_REVIEW,
                false, inReach, NONE_OPEN, forwarded)).isInstanceOf(BusinessException.class);
    }
}
