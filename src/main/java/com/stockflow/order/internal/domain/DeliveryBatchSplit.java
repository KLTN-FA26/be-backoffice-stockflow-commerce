package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * How a quote line's cartons are spread over the planned delivery batches (VC-10; HOP-DONG-API §1.2). The contract has
 * always given each batch its own cartons, while the quote only divided evenly; now each line says how many of its
 * cartons go in each batch, and each batch's vehicles are estimated on their own (VC-5), so the budget is priced on the
 * deliveries the customer will actually get.
 *
 * <p>Pure: the server's default when a line comes without a split, and the three rules a split must keep. Rules 1 and 3
 * span rows (a line against the quote's batch count, a batch across lines), so only the aggregate states them; rule 2
 * is also {@code ck_quote_line_batch_cartons}.</p>
 */
public final class DeliveryBatchSplit {

    /** As many batches as a contract has rows ({@link ContractTerms#MAX_ROWS}). */
    public static final int MAX_BATCHES = ContractTerms.MAX_ROWS;

    private DeliveryBatchSplit() {
    }

    /**
     * The even split: {@code base = cartons / batches}, and the first {@code cartons mod batches} batches one more.
     * 7 over 3 is {@code [3, 2, 2]}; 300 over 2 is {@code [150, 150]}.
     */
    public static List<Integer> even(int cartons, int batches) {
        if (batches < 1 || batches > MAX_BATCHES) {
            throw new IllegalArgumentException("1 to " + MAX_BATCHES + " batches, not " + batches);
        }
        if (cartons < 0) {
            throw new IllegalArgumentException("cartons are not negative");
        }
        int base = cartons / batches;
        int extra = cartons % batches;
        List<Integer> split = new ArrayList<>(batches);
        for (int k = 1; k <= batches; k++) {
            split.add(base + (k <= extra ? 1 : 0));
        }
        return List.copyOf(split);
    }

    /**
     * One carton line as the rules read it.
     *
     * @param index        its position in the request, for the field name ({@code lines[index].batchCartons})
     * @param lineNo       its number, for the message
     * @param batchCartons null when the line carries no split
     */
    public record LineSplit(int index, int lineNo, int cartons, List<Integer> batchCartons) {
    }

    /**
     * The three rules, every breach named on its field: (1) each line has one figure per batch; (2) none is negative and
     * they add up to the line's cartons; (3) no batch is empty over the quote - Sales lower the batch count or move
     * cartons. Rule 3 is judged only once every line keeps rule 1, as a batch is otherwise not defined.
     *
     * @throws BusinessException 400 {@code VALIDATION_FAILED} with a field error per breach
     */
    public static void require(List<LineSplit> lines, int batches) {
        List<FieldError> errors = problems(lines, batches);
        if (!errors.isEmpty()) {
            // The refusal reads as its first breach; every breach is on its own field.
            FieldError first = errors.getFirst();
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The cartons per delivery batch do not add up: "
                    + String.join("; ", errors.stream().map(FieldError::message).toList()), errors, Map.of(),
                    first.messageKey(), first.messageArguments().toArray());
        }
    }

    /** The breaches of {@link #require}, in line order then batch order; empty when the split holds. */
    public static List<FieldError> problems(List<LineSplit> lines, int batches) {
        List<FieldError> errors = new ArrayList<>();
        boolean shaped = true;
        long[] perBatch = new long[Math.max(batches, 0)];
        for (LineSplit line : lines) {
            String field = "lines[" + line.index() + "].batchCartons";
            List<Integer> split = line.batchCartons();
            int size = split == null ? 0 : split.size();
            if (size != batches) {
                errors.add(FieldError.localized(field, "Line %d: %d batch figures for %d planned batches"
                        .formatted(line.lineNo(), size, batches), "batchCount", "refusal.quote.batchCount",
                        line.lineNo(), size, batches));
                shaped = false;
                continue;
            }
            long sum = 0;
            boolean negative = false;
            for (int k = 0; k < size; k++) {
                Integer figure = split.get(k);
                if (figure == null || figure < 0) {
                    negative = true;
                } else {
                    sum += figure;
                    perBatch[k] += figure;
                }
            }
            if (negative || sum != line.cartons()) {
                errors.add(FieldError.localized(field, "Line %d: the batches add up to %d cartons, not %d"
                        .formatted(line.lineNo(), sum, line.cartons()), "batchCartonsSum",
                        "refusal.quote.batchCartonsSum", line.lineNo(), sum, line.cartons()));
            }
        }
        if (shaped && errors.isEmpty() && !lines.isEmpty()) {
            for (int k = 0; k < batches; k++) {
                if (perBatch[k] < 1) {
                    errors.add(FieldError.localized("batches[" + k + "]", "Batch %d has no carton".formatted(k + 1),
                            "batchEmpty", "refusal.quote.batchEmpty", k + 1));
                }
            }
        }
        return List.copyOf(errors);
    }
}
