package com.stockflow.product.internal.service;

import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRepository;
import com.stockflow.product.internal.domain.PrintMethodRule;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What the storefront's guest pages may say about printing: the active print product types, the active print methods
 * with their colour limit, the layouts each prints on each type, and the minimum order and lead time the method
 * declares. Read from the same configuration the design studio and the review use ({@code product.print_methods},
 * {@code print_method_rules}, {@code print_product_types}); nothing here is a rule of its own.
 *
 * <p>Left out on purpose: inactive methods and types, a matrix cell whose type is inactive, a variant's own
 * exceptions (a guest page talks about kinds of product, not one variant: the product page's customization already
 * resolves those), the geometry of the frame (the studio's business), plate life (what plates cost is the
 * Accountant's) and every usage figure. Nothing about cost or price.</p>
 */
@Service
@Transactional(readOnly = true)
public class PublicPrintFacts {

    private final PrintMethodRepository methods;
    private final PrintProductTypeRepository types;

    PublicPrintFacts(PrintMethodRepository methods, PrintProductTypeRepository types) {
        this.methods = methods;
        this.types = types;
    }

    public record Type(String code, String name, String shape) { }

    /** One layout a method prints on one type, with the colour limit there (the method's unless the cell narrows it). */
    public record Offer(String productTypeCode, PrintLayout layout, int maxColours) { }

    public record Method(String code, String name, String customerNote, int maxColours, boolean whiteInk,
                         Integer minOrderQuantity, Integer leadTimeDays, List<Offer> offers) { }

    public record Facts(List<Type> productTypes, List<Method> methods) { }

    public Facts facts() {
        Map<UUID, PrintProductType> active = types.findAll().stream().filter(PrintProductType::isActive)
                .collect(Collectors.toMap(PrintProductType::id, Function.identity()));
        List<Type> typeList = active.values().stream()
                .sorted(Comparator.comparingInt(PrintProductType::sortOrder).thenComparing(PrintProductType::code))
                .map(t -> new Type(t.code(), t.name(), t.shape().name())).toList();
        List<Method> methodList = methods.findAll().stream()
                .filter(m -> m.status() == PrintConfigStatus.ACTIVE)
                .sorted(Comparator.comparingInt((PrintMethod m) -> m.spec().sortOrder()).thenComparing(PrintMethod::code))
                .map(m -> new Method(m.code(), m.spec().name(), m.spec().customerNote(), m.spec().maxColours(),
                        m.spec().whiteInk(), m.spec().minOrderQuantity(), m.spec().leadTimeDays(),
                        offers(m, active)))
                .toList();
        return new Facts(typeList, methodList);
    }

    private static List<Offer> offers(PrintMethod method, Map<UUID, PrintProductType> active) {
        return method.cells().stream()
                .filter(cell -> active.containsKey(cell.printProductTypeId()))
                .sorted(Comparator.comparingInt((PrintMethodRule c) -> active.get(c.printProductTypeId()).sortOrder())
                        .thenComparing(c -> active.get(c.printProductTypeId()).code())
                        .thenComparing(PrintMethodRule::layout))
                .map(cell -> new Offer(active.get(cell.printProductTypeId()).code(), cell.layout(),
                        Objects.requireNonNullElse(cell.values().maxColours(), method.spec().maxColours())))
                .toList();
    }
}
