package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.LinePrintMethods;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Whether a producer can print a production order's lines (design-3d-print plan §3.6; §10.0 decision QC of
 * 2026-12-14: checked <b>line by line</b>). A producer declaring no method prints every one; a line whose design has no
 * method is not checked; any other line is made only by a producer declaring its method.
 *
 * <p>Line by line rather than for the whole order, because drawing up takes every line a delivery batch lacks: with two
 * methods in one batch and no producer doing both, a whole-order check would never let the batch be produced. So a
 * draw-up keeps the lines the producer makes and leaves the rest for a second production order to another producer
 * ({@link #unmade}), while a production order already holding its lines is refused when given to, or sent to, a producer
 * that cannot make one of them ({@link #requirePrints}).</p>
 */
@Component
public class ProducerPrintCapability {

    /** A production order line as this check reads it: its SKU, named in a refusal, and the design it is printed to. */
    public record PrintedLine(String sku, UUID designSnapshotId) {
    }

    /** A line the producer cannot make, and the method its design was approved for. */
    public record Unmade(String sku, UUID designSnapshotId, String methodCode) {
    }

    private final LinePrintMethods lineMethods;
    private final PrintMethods printMethods;

    ProducerPrintCapability(LinePrintMethods lineMethods, PrintMethods printMethods) {
        this.lineMethods = lineMethods;
        this.printMethods = printMethods;
    }

    /**
     * The lines {@code producer} cannot make, by SKU. Nothing is read when it declares no method: it makes them all.
     * A method code that names no method any more is made by nobody who declares methods.
     */
    public List<Unmade> unmade(Producer producer, Collection<PrintedLine> lines) {
        if (producer.printMethodIds().isEmpty() || lines.isEmpty()) {
            return List.of();
        }
        Map<UUID, String> methodOfSnapshot = lineMethods.methodsOf(lines.stream().map(PrintedLine::designSnapshotId)
                .collect(Collectors.toSet()));
        Map<String, Boolean> printed = new HashMap<>();
        return lines.stream()
                .filter(line -> methodOfSnapshot.containsKey(line.designSnapshotId()))
                .map(line -> new Unmade(line.sku(), line.designSnapshotId(),
                        methodOfSnapshot.get(line.designSnapshotId())))
                .filter(line -> !printed.computeIfAbsent(line.methodCode(), code -> prints(producer, code)))
                .sorted(Comparator.comparing(Unmade::sku))
                .toList();
    }

    /**
     * @throws BusinessException {@code PRODUCER_PRINT_METHOD_NOT_DECLARED} naming the first line, by SKU, that
     *         {@code producer} cannot make
     */
    public void requirePrints(Producer producer, Collection<PrintedLine> lines) {
        List<Unmade> unmade = unmade(producer, lines);
        if (!unmade.isEmpty()) {
            throw refusal(producer, unmade);
        }
    }

    /**
     * The refusal of {@code unmade}, which is not empty: its first line by SKU named, with its method and how many other
     * lines the producer cannot make either. {@code details.lines} lists every one with its own method (owner item 9):
     * two lines of one refusal may be printed by different methods, so neither the message nor the details speak of
     * one method for all ({@code printMethod} stays the first line's, as before).
     */
    public BusinessException refusal(Producer producer, List<Unmade> unmade) {
        Unmade first = unmade.get(0);
        String methodName = printMethods.methodByCode(first.methodCode()).map(PrintMethodSummary::name)
                .orElse(first.methodCode());
        Set<String> skus = unmade.stream().map(Unmade::sku).collect(Collectors.toCollection(TreeSet::new));
        return new BusinessException(ErrorCode.PRODUCER_PRINT_METHOD_NOT_DECLARED, ("Producer %s does not declare the "
                + "print method %s of SKU %s (lines it cannot make: %s)").formatted(producer.code(), first.methodCode(),
                first.sku(), skus), List.of(), Map.of("sku", first.sku(), "printMethod", first.methodCode(),
                "producer", producer.code(), "skus", List.copyOf(skus), "lines", unmade.stream()
                        .map(line -> Map.of("sku", line.sku(), "printMethod", line.methodCode())).toList()),
                "refusal.productionOrder.printMethodNotDeclared", first.sku(), methodName, producer.code(),
                skus.size() - 1);
    }

    private boolean prints(Producer producer, String methodCode) {
        Optional<PrintMethodSummary> method = printMethods.methodByCode(methodCode);
        return method.isPresent() && producer.prints(method.get().id());
    }
}
