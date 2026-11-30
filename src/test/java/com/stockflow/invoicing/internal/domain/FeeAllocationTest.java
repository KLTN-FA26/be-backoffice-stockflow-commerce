package com.stockflow.invoicing.internal.domain;

import com.stockflow.invoicing.internal.domain.FeeAllocation.Invoiced;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The order's fee lines over the invoices of its deliveries (plan §1.4), decided from what the order's invoices already
 * carry: a plate fee once, the shipping fee adding up to the fee to the dong - whatever the rounding, and whatever was
 * closed in between.
 */
class FeeAllocationTest {

    private static Invoiced invoiced(long units, String shipping, String... plateSkus) {
        return new Invoiced(units, new BigDecimal(shipping), Set.of(plateSkus));
    }

    private static BigDecimal share(String fee, long orderUnits, long inShipment, Invoiced invoiced) {
        return FeeAllocation.shippingShare(new BigDecimal(fee), orderUnits, inShipment, invoiced);
    }

    @Test
    @DisplayName("a plate fee goes on an invoice only while no invoice of the order carries that SKU's")
    void aPlateFeeOnce() {
        assertThat(FeeAllocation.carriesPlateFee("CUP", Invoiced.NOTHING)).isTrue();
        assertThat(FeeAllocation.carriesPlateFee("CUP", invoiced(400, "0", "CUP"))).isFalse();
        assertThat(FeeAllocation.carriesPlateFee("LID", invoiced(400, "0", "CUP")))
                .as("another SKU's plate is another fee").isTrue();
        assertThat(FeeAllocation.carriesPlateFee("CUP", invoiced(400, "40000")))
                .as("invoices without it: it is still to invoice, however many deliveries went before").isTrue();
    }

    @Test
    @DisplayName("one delivery of everything carries the whole shipping fee")
    void oneDeliveryTakesTheWholeFee() {
        assertThat(share("500000", 1000, 1000, Invoiced.NOTHING)).isEqualByComparingTo("500000");
    }

    @Test
    @DisplayName("deliveries share the fee by pieces, and the shares add up to the fee to the dong")
    void sharesAddUpExactly() {
        // 100,000 over three equal deliveries: 33,333 + 33,334 + 33,333 - the running total is rounded, not each share.
        BigDecimal first = share("100000", 300, 100, Invoiced.NOTHING);
        BigDecimal second = share("100000", 300, 100, invoiced(100, "33333"));
        BigDecimal third = share("100000", 300, 100, invoiced(200, "66667"));
        assertThat(first).isEqualByComparingTo("33333");
        assertThat(second).isEqualByComparingTo("33334");
        assertThat(third).isEqualByComparingTo("33333");

        // Uneven deliveries of an awkward fee: 150, 449 and 101 of 700 pieces.
        BigDecimal a = share("999999", 700, 150, Invoiced.NOTHING);
        BigDecimal b = share("999999", 700, 449, invoiced(150, a.toPlainString()));
        BigDecimal c = share("999999", 700, 101, invoiced(599, a.add(b).toPlainString()));
        assertThat(a).isEqualByComparingTo("214286");
        assertThat(b).isEqualByComparingTo("641427");
        assertThat(c).isEqualByComparingTo("144286");
        assertThat(a.add(b).add(c)).isEqualByComparingTo("999999");
    }

    @Test
    @DisplayName("review finding 2: part of the order is closed after a delivery - the next delivery makes the fee whole")
    void aClosureBetweenDeliveriesStillAddsUpToTheFee() {
        // Fee 100,000, order of 100 pieces. Shipment 1 carries 40: 40,000.
        BigDecimal first = share("100000", 100, 40, Invoiced.NOTHING);
        assertThat(first).isEqualByComparingTo("40000");
        // 20 pieces are closed: the order now means to deliver 80. Shipment 2 carries the other 40 and completes it:
        // it takes what is left of the fee, 60,000 - not 50,000 of a fee measured against a smaller order.
        BigDecimal second = share("100000", 80, 40, invoiced(40, "40000"));
        assertThat(second).isEqualByComparingTo("60000");
        assertThat(first.add(second)).isEqualByComparingTo("100000");

        // Closed further while a delivery is still to come: 30 of 100 delivered (30,000), then the order shrinks to
        // 60; the next 20 bring it to 50 of 60 -> 83,333 owed, 53,333 on this invoice; the last 10 take 16,667.
        BigDecimal middle = share("100000", 60, 20, invoiced(30, "30000"));
        BigDecimal last = share("100000", 60, 10, invoiced(50, "83333"));
        assertThat(middle).isEqualByComparingTo("53333");
        assertThat(last).isEqualByComparingTo("16667");
        assertThat(new BigDecimal("30000").add(middle).add(last)).isEqualByComparingTo("100000");
    }

    @Test
    @DisplayName("the delivery that completes the order takes exactly what is left, never more than the fee")
    void theLastDeliveryTakesTheRemainder() {
        assertThat(share("100000", 100, 10, invoiced(90, "90000"))).isEqualByComparingTo("10000");
        assertThat(share("100000", 100, 10, invoiced(90, "89999"))).as("an earlier rounding is made up here")
                .isEqualByComparingTo("10001");
        assertThat(share("100000", 100, 10, invoiced(90, "100000"))).as("the fee is all invoiced").isEqualByComparingTo("0");
        // Deliveries past what the order still means to deliver (pieces closed after they left): still the fee.
        assertThat(share("100000", 80, 50, invoiced(50, "62500"))).isEqualByComparingTo("37500");
    }

    @Test
    @DisplayName("never below zero: an original takes nothing back when earlier invoices carry more than is owed now")
    void neverBelowZero() {
        // The order's invoices carry 60,000 for 20 pieces (the rest of what they invoiced was voided since): 30 of
        // 100 pieces with this delivery owe 30,000, which is less. Nothing is taken back on an original.
        assertThat(share("100000", 100, 10, invoiced(20, "60000"))).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("no fee, no share; nothing to measure by, the first invoice takes the fee")
    void edges() {
        assertThat(FeeAllocation.shippingShare(null, 100, 100, Invoiced.NOTHING)).isEqualByComparingTo("0");
        assertThat(share("0", 100, 100, Invoiced.NOTHING)).isEqualByComparingTo("0");
        assertThat(share("100000", 0, 10, Invoiced.NOTHING)).isEqualByComparingTo("100000");
        assertThat(share("100000", 0, 10, invoiced(10, "100000"))).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("a voided draft drawn up again gets the share that is missing, whatever was invoiced meanwhile")
    void drawnUpAgainAfterAVoid() {
        // Shipments of 100, 100, 100 of 300. The first's draft was voided after the second was invoiced (33,334 as
        // the second of two), and is drawn up again: 200 of 300 invoiced with it -> 66,667 owed, 33,333 here.
        assertThat(share("100000", 300, 100, invoiced(100, "33334"))).isEqualByComparingTo("33333");
    }

    // ---- WF-05 Q-19 (owner 2026-11-23): the fee waived for shipments that came back, and sharing by value ----------

    /** What the invoices carry when {@code value} of the order's goods, before tax, carrying {@code shipping}, is on them. */
    private static Invoiced byValue(String value, String shipping) {
        return new Invoiced(1, new BigDecimal(shipping), Set.of(), new BigDecimal(value));
    }

    private static BigDecimal owed(String feeNet, String feeGross, String waivedGross) {
        return FeeAllocation.shippingFeeOwed(new BigDecimal(feeNet), new BigDecimal(feeGross),
                new BigDecimal(waivedGross));
    }

    @Test
    @DisplayName("Q-19: the invoices carry feeNet - round_half_up(feeNet x W / feeGross); nothing waived, all of it; "
            + "everything waived, nothing - the rest invoice then carries plate fees only")
    void theFeeLessTheShareWaived() {
        assertThat(owed("100000", "108000", "0")).isEqualByComparingTo("100000");
        // One of three equal shipments back: payment waived round(108,000 / 3) = 36,000.
        assertThat(owed("100000", "108000", "36000")).isEqualByComparingTo("66667");
        assertThat(owed("100000", "108000", "108000")).isEqualByComparingTo("0");
        assertThat(FeeAllocation.shippingFeeOwed(null, null, null)).isEqualByComparingTo("0");
        // A whole return: no rest of the shipping fee, whatever was invoiced.
        assertThat(FeeAllocation.shippingRest(owed("100000", "108000", "108000"), 0, Invoiced.NOTHING))
                .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Q-19 rounding pinned: the fee kept on one invoice line, with its VAT, is what payment keeps "
            + "(feeGross - W) to within a dong, for every fee, rate and share tried")
    void theInvoiceAndPaymentAgreeToADong() {
        for (long feeNet : new long[] {1, 7, 99_999, 100_000, 100_001, 123_457, 999_999, 1_234_567}) {
            for (String rate : new String[] {"0", "5", "8", "10"}) {
                BigDecimal net = BigDecimal.valueOf(feeNet);
                BigDecimal gross = net.add(EInvoiceLine.vat(net, new BigDecimal(rate)));
                for (int share = 0; share <= 12; share++) {
                    // payment: round_half_up(feeGross x returned / order goods), here share/12 of the goods
                    BigDecimal waived = gross.multiply(BigDecimal.valueOf(share))
                            .divide(BigDecimal.valueOf(12), 0, java.math.RoundingMode.HALF_UP);
                    BigDecimal kept = FeeAllocation.shippingFeeOwed(net, gross, waived);
                    BigDecimal invoiced = kept.add(EInvoiceLine.vat(kept, new BigDecimal(rate)));
                    assertThat(invoiced.subtract(gross.subtract(waived)).abs())
                            .as("fee %d at %s%%, %d/12 back", feeNet, rate, share).isLessThanOrEqualTo(BigDecimal.ONE);
                }
            }
        }
        // The example the report gives: 100,000 at 8%, a third back - 66,667 + 5,333 = 72,000 = 108,000 - 36,000.
        BigDecimal kept = owed("100000", "108000", "36000");
        assertThat(kept.add(EInvoiceLine.vat(kept, new BigDecimal("8")))).isEqualByComparingTo("72000");
    }

    @Test
    @DisplayName("Q-19: shared by value, a delivery of many cheap pieces invoiced before a shipment of a few dear ones "
            + "came back carries its value's share - never more than payment keeps (by pieces it carried half)")
    void aCheapDeliveryInvoicedBeforeADearReturnIsNotOverInvoiced() {
        // Fee 100,000 (8%: 108,000 with VAT). A: 100 pieces worth 100,000; B: 100 pieces worth 900,000.
        BigDecimal a = FeeAllocation.shippingShareByValue(new BigDecimal("100000"), new BigDecimal("1000000"),
                new BigDecimal("100000"), Invoiced.NOTHING);
        assertThat(a).as("a tenth by value, not half by pieces").isEqualByComparingTo("10000");
        assertThat(share("100000", 200, 100, Invoiced.NOTHING)).as("by pieces it was half").isEqualByComparingTo("50000");
        // B comes back: payment waives 9/10 of 108,000 = 97,200; the invoices may carry 100,000 - 90,000 = 10,000.
        BigDecimal kept = owed("100000", "108000", "97200");
        assertThat(kept).isEqualByComparingTo("10000");
        assertThat(a).isLessThanOrEqualTo(kept);
        // Nothing is left for a rest: 100 of the 100 pieces still meant to be delivered are invoiced.
        assertThat(FeeAllocation.shippingRest(kept, 100, new Invoiced(100, a, Set.of(), new BigDecimal("100000"))))
                .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("Q-19: three deliveries of different value share the fee by value and add up to it to the dong; the "
            + "last takes the rest; a shipment back before or after makes no difference to what the others carry")
    void sharesByValueAddUp() {
        BigDecimal fee = new BigDecimal("100000");
        BigDecimal first = FeeAllocation.shippingShareByValue(fee, new BigDecimal("3000000"), new BigDecimal("700000"),
                Invoiced.NOTHING);
        BigDecimal second = FeeAllocation.shippingShareByValue(fee, new BigDecimal("3000000"),
                new BigDecimal("1100000"), byValue("700000", first.toPlainString()));
        BigDecimal third = FeeAllocation.shippingShareByValue(fee, new BigDecimal("3000000"),
                new BigDecimal("1200000"), byValue("1800000", first.add(second).toPlainString()));
        assertThat(first).isEqualByComparingTo("23333");
        assertThat(second).isEqualByComparingTo("36667");
        assertThat(first.add(second).add(third)).isEqualByComparingTo("100000");

        // The second came back first instead (1,100,000 of 3,000,000 with the same rate: 11/30 of the fee waived):
        // the other two carry 100,000 - 36,666 = 63,334 between them, the first its own share as before to a dong
        // (63,334 x 7/19 = 23,333.6).
        BigDecimal kept = owed("100000", "110000", "40333");
        BigDecimal firstAfter = FeeAllocation.shippingShareByValue(kept, new BigDecimal("1900000"),
                new BigDecimal("700000"), Invoiced.NOTHING);
        BigDecimal thirdAfter = FeeAllocation.shippingShareByValue(kept, new BigDecimal("1900000"),
                new BigDecimal("1200000"), byValue("700000", firstAfter.toPlainString()));
        assertThat(firstAfter).isEqualByComparingTo("23334");
        assertThat(firstAfter.add(thirdAfter)).isEqualByComparingTo(kept);
    }

    @Test
    @DisplayName("HOP-DONG-API-2 C3.2: each change rides whole on the first invoice, a line of its own; carried, "
            + "nothing; on a reversed original, whole again; a line answers for one change only")
    void anAddressChangeSurchargeOnce() {
        List<BigDecimal> changes = List.of(new BigDecimal("1000000"), new BigDecimal("500000"));
        java.util.function.Function<BigDecimal, BigDecimal> amount = a -> a;
        assertThat(FeeAllocation.addressChangesToCarry(changes, amount, Invoiced.NOTHING)).as("nothing invoiced")
                .containsExactlyElementsOf(changes);
        Invoiced carried = new Invoiced(100, BigDecimal.ZERO, Set.of(), BigDecimal.ZERO, changes);
        assertThat(FeeAllocation.addressChangesToCarry(changes, amount, carried))
                .as("carried by an original in force").isEmpty();
        // An original reversed after carrying them stops counting (invoicedOfOrder): what it carried is owed again.
        Invoiced afterReversal = new Invoiced(0, BigDecimal.ZERO, Set.of(), BigDecimal.ZERO, List.of());
        assertThat(FeeAllocation.addressChangesToCarry(changes, amount, afterReversal)).hasSize(2);
        // A second change after the first was invoiced: only the new one.
        Invoiced first = new Invoiced(100, BigDecimal.ZERO, Set.of(), BigDecimal.ZERO, new BigDecimal("1000000"));
        assertThat(FeeAllocation.addressChangesToCarry(changes, amount, first)).containsExactly(
                new BigDecimal("500000"));
        // Two changes of the same amount, one carried: the line answers for one of them.
        List<BigDecimal> twins = List.of(new BigDecimal("300000"), new BigDecimal("300000"));
        assertThat(FeeAllocation.addressChangesToCarry(twins, amount, new Invoiced(1, null, null, null,
                new BigDecimal("300000")))).hasSize(1);
        assertThat(FeeAllocation.addressChangesToCarry(List.of(BigDecimal.ZERO), amount, Invoiced.NOTHING))
                .as("nothing to carry of 0").isEmpty();
        assertThat(carried.addressChangeFee()).isEqualByComparingTo("1500000");
        assertThat(new Invoiced(1, null, null, null).addressChangeFee()).as("the short form carries none")
                .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("WF-05 redelivery spec PR 2 (21 BR-16): a redelivery fee is carried once, by its case - two cases of "
            + "the same amount are two fees, a case already on an invoice in force is not carried again")
    void redeliveriesAreCarriedOnceByTheirCase() {
        java.util.UUID first = java.util.UUID.randomUUID();
        java.util.UUID second = java.util.UUID.randomUUID();
        record Fee(java.util.UUID caseId, BigDecimal amount) {
        }
        List<Fee> fees = List.of(new Fee(first, new BigDecimal("500000")), new Fee(second, new BigDecimal("500000")),
                new Fee(first, new BigDecimal("500000")));

        assertThat(FeeAllocation.redeliveriesToCarry(fees, Fee::caseId, Invoiced.NOTHING))
                .as("the same amount twice is two cases; a case listed twice is one").hasSize(2)
                .extracting(Fee::caseId).containsExactly(first, second);
        Invoiced carried = new Invoiced(4, BigDecimal.ZERO, Set.of(), BigDecimal.ZERO, List.of(), Set.of(first));
        assertThat(FeeAllocation.redeliveriesToCarry(fees, Fee::caseId, carried)).extracting(Fee::caseId)
                .containsExactly(second);
        assertThat(new Invoiced(1, null, null, null).redeliveryCases()).isEmpty();
    }
}
