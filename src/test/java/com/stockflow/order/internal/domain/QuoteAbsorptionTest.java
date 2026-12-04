package com.stockflow.order.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.QuoteAbsorption.Asked;
import com.stockflow.order.internal.domain.QuoteAbsorption.Current;
import com.stockflow.order.internal.domain.QuoteAbsorption.OnExisting;
import com.stockflow.order.internal.domain.QuoteAbsorption.Planned;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Flow audit 2026-12-03 §4.4 step 5: the lines a quote ends with when Sales absorb a merge ask. */
class QuoteAbsorptionTest {

    private static final List<Current> QUOTE = List.of(new Current("CUP-A", 10), new Current("CUP-B", 6));

    @Test
    void aNewDesignComesAfterTheQuotesOwnLinesWhichKeepTheirSplit() {
        assertThat(QuoteAbsorption.plan(QUOTE, List.of(new Asked("CUP-C", 4, null)))).containsExactly(
                new Planned("CUP-A", 10, false, false), new Planned("CUP-B", 6, false, false),
                new Planned("CUP-C", 4, true, true));
    }

    @Test
    void replaceTakesTheCartonsAskedAndAddGrowsByThem() {
        assertThat(QuoteAbsorption.plan(QUOTE, List.of(new Asked("CUP-A", 12, OnExisting.REPLACE),
                new Asked("CUP-B", 3, OnExisting.ADD)))).containsExactly(
                new Planned("CUP-A", 12, true, false), new Planned("CUP-B", 9, true, false));
    }

    @Test
    void replacingWithTheSameCartonsChangesNothing() {
        assertThat(QuoteAbsorption.plan(QUOTE, List.of(new Asked("CUP-A", 10, OnExisting.REPLACE))))
                .first().isEqualTo(new Planned("CUP-A", 10, false, false));
    }

    @Test
    void aDesignAskedAsNewThatIsOnTheQuoteNowIsNotGuessed() {
        assertThatThrownBy(() -> QuoteAbsorption.plan(QUOTE, List.of(new Asked("CUP-B", 2, null))))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.QUOTE_MERGE_TARGET_CHANGED);
    }
}
