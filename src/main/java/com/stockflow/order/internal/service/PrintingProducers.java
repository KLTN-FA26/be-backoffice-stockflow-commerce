package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.LinePrintMethods;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.Producer;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Which ACTIVE producers can print each line of a pricing request (owner 20/12): a fixed fact, the same for every
 * customer asking the same, read by the coordinator's feasibility confirmation - every line needs one - and listed in
 * the costing facts so the Accountant can estimate freight. Nothing is chosen or recorded: which plant prints an order
 * is decided on its production orders, once the order is confirmed.
 *
 * <p>The rule is {@link ProducerPrintCapability}'s: a producer declaring no method prints every one, and a line whose
 * design has no method is printed by any. {@code tg_pricing_request_producible} states the same in SQL.</p>
 */
@Component
class PrintingProducers {

    /** Page size of the producer catalogue read: every active producer of the business fits. */
    private static final int CATALOGUE = 200;

    /** The capable producers of each line (by line id, in line order), and the lines no active producer prints. */
    record Capable(Map<UUID, List<Producer>> byLine, List<PricingRequest.Unprintable> unprintable) {
    }

    private final ProducerService producers;
    private final ProducerPrintCapability capability;
    private final LinePrintMethods lineMethods;

    PrintingProducers(ProducerService producers, ProducerPrintCapability capability, LinePrintMethods lineMethods) {
        this.producers = producers;
        this.capability = capability;
        this.lineMethods = lineMethods;
    }

    Capable of(PricingRequest request) {
        List<Producer> active = producers.list(null, Producer.Status.ACTIVE, 0, CATALOGUE, "name,asc").items();
        Map<UUID, String> methods = lineMethods.methodsOf(request.lines().stream()
                .map(PricingRequestLine::designSnapshotId).distinct().toList());
        Map<UUID, List<Producer>> byLine = new LinkedHashMap<>();
        List<PricingRequest.Unprintable> unprintable = new ArrayList<>();
        for (PricingRequestLine line : request.lines()) {
            List<ProducerPrintCapability.PrintedLine> printed = List.of(
                    new ProducerPrintCapability.PrintedLine(line.sku(), line.designSnapshotId()));
            List<Producer> able = active.stream().filter(p -> capability.unmade(p, printed).isEmpty()).toList();
            byLine.put(line.id(), able);
            String method = methods.get(line.designSnapshotId());
            if (able.isEmpty() && method != null) {
                unprintable.add(new PricingRequest.Unprintable(line.id(), method));
            }
        }
        return new Capable(byLine, unprintable);
    }
}
