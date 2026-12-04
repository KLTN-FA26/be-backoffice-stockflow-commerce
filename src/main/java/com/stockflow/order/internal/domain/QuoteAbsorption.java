package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The lines a quote ends with when Sales absorb a customer's merge ask (flow audit 2026-12-03 §4.4 step 5). Pure: the
 * service turns the plan into a draft and prices it as any edit is priced.
 *
 * <ul>
 *   <li>a design not on the quote is a new line, after the quote's own, at the cartons asked;</li>
 *   <li>{@code REPLACE}: the line takes the cartons asked; {@code ADD}: it grows by them;</li>
 *   <li>a line the ask leaves alone keeps its cartons and its split over the delivery batches;</li>
 *   <li>a line whose cartons change is split evenly again ({@code split} null) - Sales adjust it.</li>
 * </ul>
 *
 * <p>A design the customer asked as new that is on the quote now (Sales added it meanwhile) cannot be placed without
 * guessing whether they meant to replace or add: refused, {@code QUOTE_MERGE_TARGET_CHANGED}, and Sales decline the ask
 * so the customer asks again knowing what the quote holds.</p>
 */
public final class QuoteAbsorption {

    /** What the ask does with a line already on the quote. */
    public enum OnExisting { REPLACE, ADD }

    /** A carton line of the quote now: its SKU and cartons. */
    public record Current(String sku, int cartons) {
    }

    /** A line of the ask: the design's SKU, the cartons asked, and - for a design on the quote - what to do. */
    public record Asked(String sku, int cartons, OnExisting onExisting) {
    }

    /**
     * A line of the quote after the merge.
     *
     * @param changed whether its cartons moved (its split is drawn again)
     * @param added   whether it is new on the quote
     */
    public record Planned(String sku, int cartons, boolean changed, boolean added) {
    }

    private QuoteAbsorption() {
    }

    /**
     * @throws BusinessException 409 {@code QUOTE_MERGE_TARGET_CHANGED} for a design asked as new that is on the quote now
     */
    public static List<Planned> plan(List<Current> current, List<Asked> asked) {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(asked, "asked");
        Map<String, Planned> lines = new LinkedHashMap<>();
        current.forEach(line -> lines.put(line.sku(), new Planned(line.sku(), line.cartons(), false, false)));
        List<Planned> added = new ArrayList<>();
        for (Asked ask : asked) {
            Planned there = lines.get(ask.sku());
            if (there == null) {
                added.add(new Planned(ask.sku(), ask.cartons(), true, true));
                continue;
            }
            if (ask.onExisting() == null) {
                throw new BusinessException(ErrorCode.QUOTE_MERGE_TARGET_CHANGED, ("%s is on the quote now; the "
                        + "customer asked for it as a new line").formatted(ask.sku()))
                        .localized("refusal.quote.mergeLineOnQuoteNow", ask.sku());
            }
            int cartons = ask.onExisting() == OnExisting.ADD ? Math.addExact(there.cartons(), ask.cartons())
                    : ask.cartons();
            lines.put(ask.sku(), new Planned(ask.sku(), cartons, there.changed() || cartons != there.cartons(), false));
        }
        List<Planned> planned = new ArrayList<>(lines.values());
        planned.addAll(added);
        return List.copyOf(planned);
    }
}
