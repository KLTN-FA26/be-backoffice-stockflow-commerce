package com.stockflow.fulfillment.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static com.stockflow.fulfillment.internal.domain.LoadFreightBudget.Status.FULL;
import static com.stockflow.fulfillment.internal.domain.LoadFreightBudget.Status.NONE;
import static com.stockflow.fulfillment.internal.domain.LoadFreightBudget.Status.PARTIAL;
import static org.assertj.core.api.Assertions.assertThat;

/** When a vehicle's price needs the Sales Manager, and which approval covers it (VC-12; HOP-DONG-API §1.10). */
class FreightOverrunRuleTest {

    private static final BigDecimal BUDGET = new BigDecimal("1760000");
    private static final BigDecimal TEN = new BigDecimal("10.00");
    private static final UUID CARRIER = UUID.randomUUID();

    private static BigDecimal vnd(String amount) {
        return new BigDecimal(amount);
    }

    @Test
    @DisplayName("§1.10 worked: limit 1 936 000; 1 935 999 books, 1 936 000 needs approval (equality blocks), 2 300 000 "
            + "the same single approval at 30.68 %")
    void theWorkedNumbers() {
        assertThat(FreightOverrunRule.approvalLimit(BUDGET, TEN)).isEqualByComparingTo("1936000");
        assertThat(FreightOverrunRule.needsApproval(FULL, BUDGET, TEN, vnd("1935999"))).isFalse();
        assertThat(FreightOverrunRule.needsApproval(FULL, BUDGET, TEN, vnd("1935999.9999"))).isFalse();
        assertThat(FreightOverrunRule.needsApproval(FULL, BUDGET, TEN, vnd("1936000"))).isTrue();
        assertThat(FreightOverrunRule.needsApproval(FULL, BUDGET, TEN, vnd("2300000"))).isTrue();
        assertThat(FreightOverrunRule.overrunPercent(vnd("2300000"), BUDGET)).isEqualByComparingTo("30.68");
        assertThat(FreightOverrunRule.overrunPercent(vnd("1900000"), BUDGET)).isEqualByComparingTo("7.95");
    }

    @Test
    @DisplayName("review fix 2026-12-01: only FULL is checked - PARTIAL (an incomplete budget) is skipped like NONE "
            + "(no budget: delivery not blocked); a price of 0 never needs one")
    void whatIsChecked() {
        assertThat(FreightOverrunRule.needsApproval(FULL, BUDGET, TEN, vnd("1936000"))).isTrue();
        assertThat(FreightOverrunRule.needsApproval(PARTIAL, BUDGET, TEN, vnd("1936000"))).isFalse();
        assertThat(FreightOverrunRule.needsApproval(PARTIAL, BUDGET, TEN, vnd("99000000"))).isFalse();
        assertThat(FreightOverrunRule.needsApproval(NONE, null, TEN, vnd("99000000"))).isFalse();
        assertThat(FreightOverrunRule.needsApproval(FULL, BUDGET, TEN, BigDecimal.ZERO)).isFalse();
        assertThat(FreightOverrunRule.needsApproval(FULL, BUDGET, TEN, null)).isFalse();
    }

    @Test
    @DisplayName("a budget of 0: any price above 0 needs approval, its overrun percent is null; threshold 0: from the budget")
    void edges() {
        assertThat(FreightOverrunRule.needsApproval(FULL, BigDecimal.ZERO, TEN, vnd("1"))).isTrue();
        assertThat(FreightOverrunRule.overrunPercent(vnd("1"), BigDecimal.ZERO)).isNull();
        assertThat(FreightOverrunRule.needsApproval(FULL, BUDGET, BigDecimal.ZERO, BUDGET)).isTrue();
        assertThat(FreightOverrunRule.needsApproval(FULL, BUDGET, BigDecimal.ZERO, vnd("1759999"))).isFalse();
        assertThat(FreightOverrunRule.approvalLimit(null, TEN)).isNull();
    }

    @Test
    @DisplayName("O-11: an approval covers the same carrier and budget up to its price; another carrier, a higher price "
            + "or changed goods need a new one")
    void coverage() {
        var approval = new FreightOverrunRule.Approval(UUID.randomUUID(), CARRIER, BUDGET, vnd("2000000"));

        assertThat(FreightOverrunRule.covers(approval, CARRIER, BUDGET, vnd("2000000"))).isTrue();
        assertThat(FreightOverrunRule.covers(approval, CARRIER, vnd("1760000.0000"), vnd("1950000"))).isTrue();
        assertThat(FreightOverrunRule.covers(approval, UUID.randomUUID(), BUDGET, vnd("1950000")))
                .as("another carrier").isFalse();
        assertThat(FreightOverrunRule.covers(approval, CARRIER, BUDGET, vnd("2000001"))).as("a higher price").isFalse();
        assertThat(FreightOverrunRule.covers(approval, CARRIER, vnd("1700000"), vnd("1950000")))
                .as("the goods on the vehicle changed").isFalse();
    }

    @Test
    @DisplayName("of several approvals, the lowest approved price that covers the booking")
    void covering() {
        var low = new FreightOverrunRule.Approval(UUID.randomUUID(), CARRIER, BUDGET, vnd("1950000"));
        var high = new FreightOverrunRule.Approval(UUID.randomUUID(), CARRIER, BUDGET, vnd("2100000"));

        assertThat(FreightOverrunRule.covering(List.of(high, low), CARRIER, BUDGET, vnd("1940000"))).contains(low);
        assertThat(FreightOverrunRule.covering(List.of(high, low), CARRIER, BUDGET, vnd("2000000"))).contains(high);
        assertThat(FreightOverrunRule.covering(List.of(high, low), CARRIER, BUDGET, vnd("2200000"))).isEmpty();
    }
}
