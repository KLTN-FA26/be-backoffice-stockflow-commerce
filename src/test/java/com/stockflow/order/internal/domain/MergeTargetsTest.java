package com.stockflow.order.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Flow audit 2026-12-03 §4.2: the one table of which quote takes a customer's merge ask. */
class MergeTargetsTest {

    private static MergeTargets.Target quote(QuoteStatus status) {
        return new MergeTargets.Target(status, false, false, false, null, null);
    }

    private static MergeTargets.Target converted(String orderStatus, String contractStatus) {
        return new MergeTargets.Target(QuoteStatus.CONVERTED, false, false, false, orderStatus, contractStatus);
    }

    @Test
    void aQuoteStillBeingWorkedOnTakesIt() {
        assertThat(MergeTargets.refusal(quote(QuoteStatus.DRAFT))).isNull();
        assertThat(MergeTargets.refusal(quote(QuoteStatus.CHANGES_REQUESTED))).isNull();
        assertThat(MergeTargets.refusal(quote(QuoteStatus.SENT))).as("sent and valid: changes asked for the customer")
                .isNull();
    }

    @Test
    void aSentQuotePastItsValidityAndAnEndedOneDoNot() {
        assertThat(MergeTargets.refusal(new MergeTargets.Target(QuoteStatus.SENT, false, false, true, null, null)))
                .isEqualTo(MergeTargets.EXPIRED);
        assertThat(MergeTargets.refusal(quote(QuoteStatus.EXPIRED))).isEqualTo(MergeTargets.EXPIRED);
        assertThat(MergeTargets.refusal(quote(QuoteStatus.CANCELLED))).isEqualTo(MergeTargets.CANCELLED);
    }

    @Test
    void anAcceptedQuoteIsConvertedFirst() {
        assertThat(MergeTargets.refusal(quote(QuoteStatus.ACCEPTED))).isEqualTo(MergeTargets.ACCEPTED_CONVERT_FIRST);
    }

    @Test
    void aLegacyQuoteOrASupplementTakesNone() {
        assertThat(MergeTargets.refusal(new MergeTargets.Target(QuoteStatus.DRAFT, false, true, false, null, null)))
                .isEqualTo(MergeTargets.LEGACY);
        assertThat(MergeTargets.refusal(new MergeTargets.Target(QuoteStatus.DRAFT, true, false, false, null, null)))
                .isEqualTo(MergeTargets.SUPPLEMENT);
    }

    @Test
    void aConvertedQuoteTakesItWhileItsOrderMayStillChange() {
        assertThat(MergeTargets.refusal(converted("DRAFT", null))).isNull();
        assertThat(MergeTargets.refusal(converted("PENDING_CONTRACT", "SENT"))).isNull();
        assertThat(MergeTargets.refusal(converted("PENDING_CONTRACT", "DRAFT"))).isNull();
        assertThat(MergeTargets.refusal(converted("PENDING_CONTRACT", "CUSTOMER_SIGNED")))
                .isEqualTo(MergeTargets.CUSTOMER_SIGNED);
        assertThat(MergeTargets.refusal(converted("CONFIRMED", "SIGNED"))).isEqualTo(MergeTargets.SIGNED);
        assertThat(MergeTargets.refusal(converted("CONFIRMED", null))).isEqualTo(MergeTargets.ORDER_NOT_DRAFT);
        assertThat(MergeTargets.refusal(converted("CANCELLED", "CANCELLED"))).isEqualTo(MergeTargets.ORDER_CANCELLED);
    }

    @Test
    void aQuoteWithAnAddressTakesAnAskOfThatAddressOnly() {
        UUID address = UUID.randomUUID();
        assertThat(MergeTargets.address(null, address)).as("no address yet: merging snapshots the ask's").isNull();
        assertThat(MergeTargets.address(address, address)).isNull();
        assertThat(MergeTargets.address(address, UUID.randomUUID())).isEqualTo(MergeTargets.OTHER_ADDRESS);
        assertThat(MergeTargets.address(address, new UUID(0, 0))).isEqualTo(MergeTargets.OTHER_ADDRESS);
    }
}
