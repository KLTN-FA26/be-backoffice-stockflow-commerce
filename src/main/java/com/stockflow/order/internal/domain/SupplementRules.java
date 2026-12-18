package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.OrderStatus;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The rules of a supplementary quote (flow audit 2026-12-03 §6), pure: when an order may still be amended by one, and
 * what each line Sales writes does to the order. Kept apart from the services so the same answer is given when the
 * supplement is opened, edited and accepted - the order may have moved in between (the customer signing in another tab).
 */
public final class SupplementRules {

    /** {@code details.reason} of {@code QUOTE_SUPPLEMENT_NOT_ALLOWED}. */
    public static final String ORDER_NOT_DRAFT = "ORDER_NOT_DRAFT";
    public static final String ORDER_CANCELLED = "ORDER_CANCELLED";
    public static final String CONTRACT_CUSTOMER_SIGNED = "CONTRACT_CUSTOMER_SIGNED";
    public static final String CONTRACT_SIGNED = "CONTRACT_SIGNED";
    /**
     * An order line not in cartons: the supplement could not rebuild its delivery plan. A line's shipping surcharge is no
     * longer asked for (owner decision 18/12/2026: there is no shipping fee, the unit price includes delivery).
     */
    public static final String ORDER_WITHOUT_SHIPPING_PLAN = "ORDER_WITHOUT_SHIPPING_PLAN";

    /** {@code details.reason} of {@code QUOTE_SUPPLEMENT_LINE_INVALID}. */
    public static final String USE_CHANGE = "USE_CHANGE";
    public static final String CHANGE_AND_REMOVE = "CHANGE_AND_REMOVE";
    public static final String NOT_ON_ORDER = "NOT_ON_ORDER";
    public static final String SKU_OF_OTHER_LINE = "SKU_OF_OTHER_LINE";

    private SupplementRules() {
    }

    /**
     * Whether a supplementary quote may amend the order now: a DRAFT order, or one whose contract waits for the customer
     * (PENDING_CONTRACT), with no contract the customer signed - once signed, what was agreed is the contract's
     * (14 BR-14), and a change is a new order. Nothing is held for a DRAFT or PENDING_CONTRACT order.
     *
     * @param contract the order's live contract's status; null when it has none (none drawn up, or cancelled)
     * @throws BusinessException 409 {@code QUOTE_SUPPLEMENT_NOT_ALLOWED} with {@code details.reason}
     */
    public static void requireAmendable(Order order, SalesContractStatus contract) {
        String reason = refusal(order, contract);
        if (reason != null) {
            throw new BusinessException(ErrorCode.QUOTE_SUPPLEMENT_NOT_ALLOWED, ("Order %s can no longer be changed "
                    + "by a supplementary quote (%s)").formatted(order.orderNumber().value(), reason), List.of(),
                    Map.of("reason", reason), "refusal.quote.supplementNotAllowed." + reason,
                    order.orderNumber().value());
        }
    }

    /** The reason {@link #requireAmendable} refuses, or null. */
    public static String refusal(Order order, SalesContractStatus contract) {
        if (order.status() == OrderStatus.CANCELLED) {
            return ORDER_CANCELLED;
        }
        if (contract == SalesContractStatus.CUSTOMER_SIGNED) {
            return CONTRACT_CUSTOMER_SIGNED;
        }
        if (contract != null && contract != SalesContractStatus.DRAFT && contract != SalesContractStatus.SENT
                && contract != SalesContractStatus.CANCELLED) {
            return CONTRACT_SIGNED;
        }
        if (order.status() != OrderStatus.DRAFT && order.status() != OrderStatus.PENDING_CONTRACT) {
            return ORDER_NOT_DRAFT;
        }
        if (order.lines().stream().anyMatch(OrderLine::isReserved)) {
            return ORDER_NOT_DRAFT;
        }
        if (order.lines().stream().anyMatch(line -> line.cartons() == null)) {
            return ORDER_WITHOUT_SHIPPING_PLAN;
        }
        return null;
    }

    /** A line as Sales writes it on a supplement: its SKU and, for a change, the order line it changes. */
    public record Asked(String sku, UUID amendsOrderLineId) { }

    /**
     * What the lines Sales wrote do to the order.
     *
     * @param amended per asked line, in order, the order line it changes; null for a line it adds
     * @param kept    the order lines neither named nor removed: the supplement keeps them as they are (KEEP)
     * @param removed the order lines removed
     */
    public record Plan(List<OrderLine> amended, List<OrderLine> kept, List<OrderLine> removed) { }

    /**
     * Sorts the lines Sales wrote against the order (§6.3): a line naming an order line changes it - of the same SKU,
     * once; a line naming none adds a SKU not on the order (one on it is {@code USE_CHANGE}); a removed line is one of
     * the order's, not changed as well ({@code CHANGE_AND_REMOVE}); and something is left of the order
     * ({@code QUOTE_SUPPLEMENT_EMPTIES_ORDER}: an order with no line is cancelled, not amended).
     *
     * @throws BusinessException 400 {@code QUOTE_SUPPLEMENT_LINE_INVALID} with {@code details.reason}, naming the line;
     *                           409 {@code QUOTE_SUPPLEMENT_EMPTIES_ORDER}
     */
    public static Plan plan(String quoteNumber, List<OrderLine> orderLines, List<Asked> asked,
                            Collection<UUID> removedOrderLineIds) {
        Map<UUID, OrderLine> byId = new HashMap<>();
        Map<String, OrderLine> bySku = new HashMap<>();
        orderLines.forEach(line -> {
            byId.put(line.id(), line);
            bySku.put(key(line.sku().code()), line);
        });
        Set<UUID> removedIds = new LinkedHashSet<>(removedOrderLineIds == null ? List.of() : removedOrderLineIds);
        for (UUID id : removedIds) {
            if (!byId.containsKey(id)) {
                throw invalid(quoteNumber, "removedOrderLineIds", NOT_ON_ORDER);
            }
        }
        List<OrderLine> amended = new ArrayList<>();
        Set<UUID> named = new HashSet<>();
        for (int i = 0; i < asked.size(); i++) {
            Asked line = asked.get(i);
            String field = "lines[" + i + "]";
            if (line.amendsOrderLineId() == null) {
                if (bySku.containsKey(key(line.sku()))) {
                    throw invalid(quoteNumber, field + ".amendsOrderLineId", USE_CHANGE);
                }
                amended.add(null);
                continue;
            }
            OrderLine target = byId.get(line.amendsOrderLineId());
            if (target == null) {
                throw invalid(quoteNumber, field + ".amendsOrderLineId", NOT_ON_ORDER);
            }
            if (!key(target.sku().code()).equals(key(line.sku()))) {
                throw invalid(quoteNumber, field + ".sku", SKU_OF_OTHER_LINE);
            }
            if (removedIds.contains(target.id())) {
                throw invalid(quoteNumber, field + ".amendsOrderLineId", CHANGE_AND_REMOVE);
            }
            if (!named.add(target.id())) {
                throw invalid(quoteNumber, field + ".amendsOrderLineId", SKU_OF_OTHER_LINE);
            }
            amended.add(target);
        }
        List<OrderLine> kept = orderLines.stream()
                .filter(line -> !named.contains(line.id()) && !removedIds.contains(line.id())).toList();
        List<OrderLine> removed = orderLines.stream().filter(line -> removedIds.contains(line.id())).toList();
        if (asked.isEmpty() && kept.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_SUPPLEMENT_EMPTIES_ORDER, ("Supplementary quote %s removes "
                    + "every line of the order; cancel the order instead").formatted(quoteNumber))
                    .localized("refusal.quote.supplementEmptiesOrder", quoteNumber);
        }
        return new Plan(amended, kept, removed);
    }

    /**
     * Whether a line naming an order line changes it: other cartons, another price of one piece at them, or another
     * surcharge - the shipping surcharge per carton or the carton surcharge (amount or reason). A line written back as
     * it is keeps the order line - the form sends the whole order back, untouched lines included. A surcharge counts:
     * a line whose only change is its surcharge, taken for KEEP, would carry the order's old values on the order and
     * the new ones on the supplement's fee lines, and the order would refuse the amendment at acceptance (audit round 2
     * Q1).
     */
    public static boolean changes(OrderLine line, int cartons, BigDecimal unitPrice,
                                  BigDecimal shippingSurchargePerCarton, CartonSurcharge cartonSurcharge) {
        return line.cartons() == null || line.cartons() != cartons
                || line.unitPrice().amount().compareTo(unitPrice) != 0
                || !sameAmount(line.shippingSurchargePerCarton(), shippingSurchargePerCarton)
                || !java.util.Objects.equals(line.cartonSurcharge(), cartonSurcharge);
    }

    /** {@link #changes} without the surcharges: the cartons and the price of one piece only. */
    public static boolean changes(OrderLine line, int cartons, BigDecimal unitPrice) {
        return changes(line, cartons, unitPrice, line.shippingSurchargePerCarton(), line.cartonSurcharge());
    }

    private static boolean sameAmount(BigDecimal a, BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    /**
     * A supplement sent changes something (§6.3): a line added or changed, or one removed.
     *
     * @throws BusinessException 400 {@code QUOTE_SUPPLEMENT_EMPTY}
     */
    public static void requireChanges(String quoteNumber, List<QuoteLine> lines, List<QuoteLineRemoval> removals) {
        boolean changed = !removals.isEmpty() || lines.stream().anyMatch(line -> line.amendment() != null
                && line.amendment().role() != QuoteLine.LineRole.KEEP);
        if (!changed) {
            throw new BusinessException(ErrorCode.QUOTE_SUPPLEMENT_EMPTY, ("Supplementary quote %s changes nothing on "
                    + "the order yet").formatted(quoteNumber)).localized("refusal.quote.supplementEmpty", quoteNumber);
        }
    }

    private static BusinessException invalid(String quoteNumber, String field, String reason) {
        return new BusinessException(ErrorCode.QUOTE_SUPPLEMENT_LINE_INVALID, ("Supplementary quote %s: %s cannot be "
                + "added, changed or removed this way (%s)").formatted(quoteNumber, field, reason),
                List.of(FieldError.localized(field, reason, reason, "refusal.quote.supplementLine." + reason)),
                Map.of("reason", reason), "refusal.quote.supplementLineInvalid", quoteNumber);
    }

    private static String key(String sku) {
        return sku == null ? "" : sku.strip().toUpperCase(Locale.ROOT);
    }
}
