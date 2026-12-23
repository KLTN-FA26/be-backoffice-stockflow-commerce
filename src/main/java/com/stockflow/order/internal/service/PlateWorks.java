package com.stockflow.order.internal.service;

import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.order.internal.domain.PlateFeeRule;
import com.stockflow.order.internal.domain.PlateSet;
import com.stockflow.order.internal.domain.QuoteFee;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Says what is made for each SKU ({@link PlateWork}) from what {@link PlateFeeRule} decided, for the pricing request, the
 * draft quote and the quote as sent. A fixed number of reads whatever the SKUs.
 */
@Component
class PlateWorks {

    private final PlateFees plates;
    private final SkuDesigns skuDesigns;
    private final PrintMethods printMethods;
    private final PlateUsageQuery usage;

    PlateWorks(PlateFees plates, SkuDesigns skuDesigns, PrintMethods printMethods, PlateUsageQuery usage) {
        this.plates = plates;
        this.skuDesigns = skuDesigns;
        this.printMethods = printMethods;
        this.usage = usage;
    }

    /** What an order of {@code skus} together means for their plates, worked out now: a making shared is named once. */
    Map<String, PlateWork> of(Collection<String> skus) {
        List<String> asked = skus.stream().distinct().toList();
        return asked.isEmpty() ? Map.of() : of(PlateFeeRule.decide(asked, plates.feeFacts(asked)));
    }

    /** What {@code verdicts}, already decided, mean. */
    Map<String, PlateWork> of(Map<String, PlateFeeRule.Verdict> verdicts) {
        if (verdicts.isEmpty()) {
            return Map.of();
        }
        Map<String, LocalDate> keptUntil = plates.keptUntil(verdicts.keySet());
        Map<String, Prints> prints = printsOf(verdicts.keySet());
        Map<String, String> methods = methodNames();
        Map<String, PlateWork> works = new LinkedHashMap<>();
        verdicts.forEach((sku, verdict) -> {
            Prints print = prints.getOrDefault(sku, Prints.UNKNOWN);
            // The plates' own method, which the price list goes by; the design's for a SKU with no plate set.
            String method = verdict.set() == null ? print.methodCode() : verdict.set().set().methodCode();
            works.put(sku, new PlateWork(verdict.decision().name(), verdict.reason().name(), method,
                    method == null ? null : methods.getOrDefault(method, print.methodName()), print.totalPlates(),
                    keptUntil.get(sku), makings(verdict)));
        });
        return works;
    }

    /**
     * What a SKU is printed with, from its approved design, which never changes.
     *
     * @param totalPlates null when the design does not say how many plates it prints with
     */
    record Prints(String methodCode, String methodName, Integer totalPlates) {
        static final Prints UNKNOWN = new Prints(null, null, null);
    }

    /** A SKU without an approved design is absent. */
    Map<String, Prints> printsOf(Collection<String> skus) {
        Set<String> asked = new TreeSet<>(skus);
        Map<String, Prints> prints = new LinkedHashMap<>();
        if (asked.isEmpty()) {
            return prints;
        }
        for (Map.Entry<String, SkuDesign> entry : skuDesigns.ofSkus(asked).entrySet()) {
            DesignPrint print = entry.getValue().print();
            if (print != null) {
                prints.put(entry.getKey(), new Prints(print.methodCode(), print.methodName(),
                        print.plateCount() > 0 ? print.plateCount() : null));
            }
        }
        return prints;
    }

    /**
     * The makings a plate fee line charges, by fee: the cost each was charged at, and the plates of its set, which never
     * change. One plate's price is worked out from the two, so a quote sent shows what was agreed whatever the list says
     * now; null when the cost is not a whole price times the plates.
     */
    Map<UUID, List<PlateWork.Making>> charged(Map<UUID, QuoteFee.PlateCharge> charges) {
        Set<UUID> sets = charges.values().stream().flatMap(c -> c.makings().stream())
                .map(QuoteFee.PlateCharge.Making::setId).collect(Collectors.toSet());
        Map<UUID, Integer> counts = sets.isEmpty() ? Map.of() : usage.plateCounts(sets);
        Map<UUID, List<PlateWork.Making>> makings = new LinkedHashMap<>();
        charges.forEach((fee, charge) -> makings.put(fee, charge.makings().stream().map(m -> {
            int count = counts.getOrDefault(m.setId(), 0);
            return new PlateWork.Making(m.setId(), m.cause().name(), count, unitPrice(m.cost(), count), m.cost());
        }).toList()));
        return makings;
    }

    /** What {@code cost} makes of one plate, when it is a whole price times {@code plates}; else null. */
    static BigDecimal unitPrice(BigDecimal cost, int plates) {
        if (cost == null || plates <= 0) {
            return null;
        }
        BigDecimal[] parts = cost.divideAndRemainder(BigDecimal.valueOf(plates));
        return parts[1].signum() == 0 ? parts[0] : null;
    }

    private static List<PlateWork.Making> makings(PlateFeeRule.Verdict verdict) {
        if (verdict.required()) {
            return verdict.makings().stream().map(m -> making(m.set().set())).toList();
        }
        // Decided and not priced: Sales see what will be made, and that its price is missing.
        return verdict.reason() == PlateFeeRule.Reason.PLATE_COST_MISSING ? List.of(making(verdict.set().set()))
                : List.of();
    }

    private static PlateWork.Making making(PlateSet set) {
        return new PlateWork.Making(set.id(), set.cause().name(), set.plateCount(), set.unitPrice(), set.cost());
    }

    private Map<String, String> methodNames() {
        return printMethods.all().stream().collect(Collectors.toMap(PrintMethodSummary::code,
                PrintMethodSummary::name));
    }
}
