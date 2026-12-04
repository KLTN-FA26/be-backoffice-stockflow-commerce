package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.stockflow.design.internal.domain.MergeAsk.OnExisting;
import com.stockflow.design.internal.domain.MergeAsk.Outcome;
import com.stockflow.design.internal.domain.MergeAsk.State;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Flow audit 2026-12-03 §4: a merge ask's state, derived as ck_dpqr_merge_shape states it. */
class MergeAskTest {

    private static final UUID QUOTE = UUID.randomUUID();

    @Test
    void theStateIsReadFromTheRequestTheQuoteAndTheOutcome() {
        assertThat(MergeAsk.stateOf(true, null, null)).isEqualTo(State.NONE);
        assertThat(MergeAsk.stateOf(true, QUOTE, null)).isEqualTo(State.PENDING);
        assertThat(MergeAsk.stateOf(false, QUOTE, Outcome.ABSORBED)).isEqualTo(State.ABSORBED);
        assertThat(MergeAsk.stateOf(true, QUOTE, Outcome.DECLINED)).isEqualTo(State.DECLINED);
        assertThat(MergeAsk.stateOf(false, QUOTE, Outcome.WITHDRAWN)).isEqualTo(State.WITHDRAWN);
    }

    @Test
    void onlyAWaitingAskIsDecided() {
        MergeAsk.requirePending(State.PENDING, QUOTE);
        assertThatThrownBy(() -> MergeAsk.requirePending(State.ABSORBED, QUOTE))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> MergeAsk.requirePending(State.NONE, QUOTE)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aDeclineSaysWhyInAtMost500Characters() {
        assertThat(MergeAsk.requireReason("  out of stock  ")).isEqualTo("out of stock");
        assertThatThrownBy(() -> MergeAsk.requireReason(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MergeAsk.requireReason(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MergeAsk.requireReason("x".repeat(501))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aDesignAskedAgainReplacesOrAdds() {
        assertThat(MergeAsk.cartonsAskedAgain(5, 3, OnExisting.REPLACE)).isEqualTo(3);
        assertThat(MergeAsk.cartonsAskedAgain(5, 3, OnExisting.ADD)).isEqualTo(8);
    }
}
