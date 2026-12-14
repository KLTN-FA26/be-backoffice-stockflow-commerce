package com.stockflow.payment.internal.domain;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Where a reduction's value comes off (kltn-docs 15 §4.6 step 19b, BR-37; TT-2), worked out from the order's
 * installments and never stored: first what is unpaid of the remainders ("phần còn lại", BR-38) of the batches whose
 * cartons were reduced - or, none of them split, of the installments tied to those batches - then what is unpaid of the
 * others, from the last up. A fee item is never lowered, nor what was paid; what no installment can take is the excess,
 * payable to the customer (BR-36).
 *
 * <p>"From the last up" is the plan's order read backwards; a remainder stands just after its original.</p>
 */
public final class ReductionPlan {

    /** What comes off one installment. */
    public record Cut(UUID installmentId, BigDecimal amount) {
    }

    /** The cuts in the order they are made, and what is left over for the customer. */
    public record Result(List<Cut> cuts, BigDecimal excess) {

        public BigDecimal applied() {
            return cuts.stream().map(Cut::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    private ReductionPlan() {
    }

    /**
     * @param installments the order's installments (fee items and every status among them)
     * @param batches      the delivery batches of the cartons reduced
     * @param value        the value reduced, whole, &gt; 0
     */
    public static Result of(List<Installment> installments, Set<UUID> batches, BigDecimal value) {
        Objects.requireNonNull(value, "value");
        if (value.signum() <= 0) {
            throw new IllegalArgumentException("A reduction lowers a positive amount, not " + value);
        }
        Set<UUID> reduced = batches == null ? Set.of() : batches;
        List<Installment> open = installments.stream()
                .filter(i -> !i.isFeeItem() && i.status().takesMoney() && i.outstanding().signum() > 0)
                .sorted(Comparator.comparingDouble(ReductionPlan::place).reversed()).toList();
        List<Installment> first = open.stream()
                .filter(i -> i.isRemainder() && reduced.contains(i.deliveryBatchId())).toList();
        if (first.isEmpty()) {
            first = open.stream().filter(i -> i.deliveryBatchId() != null && reduced.contains(i.deliveryBatchId()))
                    .toList();
        }
        List<Installment> order = new ArrayList<>(first);
        open.stream().filter(i -> !order.contains(i)).forEach(order::add);
        List<Cut> cuts = new ArrayList<>();
        BigDecimal left = value;
        for (Installment installment : order) {
            if (left.signum() == 0) {
                break;
            }
            BigDecimal take = installment.outstanding().min(left);
            cuts.add(new Cut(installment.id(), take));
            left = left.subtract(take);
        }
        return new Result(List.copyOf(cuts), left);
    }

    /** Its place in the plan: a remainder just after its original. */
    private static double place(Installment installment) {
        return installment.isRemainder() ? installment.seq() - Installment.REMAINDER_SEQ_OFFSET + 0.5
                : installment.seq();
    }
}
