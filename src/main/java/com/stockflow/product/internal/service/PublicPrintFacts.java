package com.stockflow.product.internal.service;

import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRepository;
import com.stockflow.product.internal.domain.PrintMethodRule;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import com.stockflow.product.internal.entity.PrintAreaJpaEntity;
import com.stockflow.product.internal.entity.ProductJpaEntity;
import com.stockflow.product.internal.entity.VariantJpaEntity;
import com.stockflow.product.internal.repository.PrintAreaJpaRepository;
import com.stockflow.product.internal.repository.ProductJpaRepository;
import com.stockflow.product.internal.repository.VariantJpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What the storefront's guest pages may say about printing: the active print product types, the active print methods
 * with their colour limit, the layouts each prints on each type, and the minimum order and lead time the method
 * declares. Read from the same configuration the design studio and the review use ({@code product.print_methods},
 * {@code print_method_rules}, {@code print_product_types}); nothing here is a rule of its own.
 *
 * <p>Print areas in millimetres come from where the system keeps them, and only there: a matrix cell's own frame
 * ({@code print_method_rules.frame_width_mm / frame_height_mm}, a cup printed on one or two sides), and a template's
 * computed print areas ({@code product.print_areas}). A type has no print area of its own - every template of it is
 * its own size - so a type lists up to {@link #TEMPLATES_PER_TYPE} real templates with theirs, chosen the way the
 * studio finds a template's type ({@link com.stockflow.product.internal.domain.PrintRuleResolver}, through
 * {@link PrintOptionService}). Only templates a guest could already reach are listed: active, on a published variant
 * of a published product (13 BR-19), the same filter as the anonymous gallery.</p>
 *
 * <p>Left out on purpose: inactive methods and types, a matrix cell whose type is inactive, a variant's own
 * exceptions (a guest page talks about kinds of product, not one variant: the product page's customization already
 * resolves those), margins, bleed and seams (the studio's business), plate life (what plates cost is the
 * Accountant's), every usage figure and every id. Nothing about cost or price.</p>
 */
@Service
@Transactional(readOnly = true)
public class PublicPrintFacts {

    /** Enough real sizes to draw a type's range on a guest page, few enough to stay a summary. */
    static final int TEMPLATES_PER_TYPE = 4;

    private final PrintMethodRepository methods;
    private final PrintProductTypeRepository types;
    private final PrintOptionService options;
    private final VariantJpaRepository variants;
    private final ProductJpaRepository products;
    private final PrintAreaJpaRepository areas;

    PublicPrintFacts(PrintMethodRepository methods, PrintProductTypeRepository types, PrintOptionService options,
                     VariantJpaRepository variants, ProductJpaRepository products, PrintAreaJpaRepository areas) {
        this.methods = methods;
        this.types = types;
        this.options = options;
        this.variants = variants;
        this.products = products;
        this.areas = areas;
    }

    /** One printable surface of a template, its flat bounding box in millimetres; {@code shape} rect or annular-sector. */
    public record Area(String code, String name, BigDecimal widthMm, BigDecimal heightMm, String shape) { }

    /** A real template of a type: its name, its variant's name (the size, as sold) and its print areas. */
    public record Template(String name, String variantName, List<Area> printAreas) { }

    public record Type(String code, String name, String shape, List<Template> templates) { }

    /**
     * One layout a method prints on one type, with the colour limit there (the method's unless the cell narrows it)
     * and the frame the cell declares: width null when the layout has no frame (all round, a bag, a box), height null
     * when the frame is as tall as the template's printable band.
     */
    public record Offer(String productTypeCode, PrintLayout layout, int maxColours, BigDecimal frameWidthMm,
                        BigDecimal frameHeightMm) { }

    public record Method(String code, String name, String customerNote, int maxColours, boolean whiteInk,
                         Integer minOrderQuantity, Integer leadTimeDays, List<Offer> offers) { }

    public record Facts(List<Type> productTypes, List<Method> methods) { }

    public Facts facts() {
        Map<UUID, PrintProductType> active = types.findAll().stream().filter(PrintProductType::isActive)
                .collect(Collectors.toMap(PrintProductType::id, Function.identity()));
        List<PrintMethod> every = methods.findAll();
        Map<UUID, List<Template>> templates = templatesByType(every, active);
        List<Type> typeList = active.values().stream()
                .sorted(Comparator.comparingInt(PrintProductType::sortOrder).thenComparing(PrintProductType::code))
                .map(t -> new Type(t.code(), t.name(), t.shape().name(), templates.getOrDefault(t.id(), List.of())))
                .toList();
        List<Method> methodList = every.stream()
                .filter(m -> m.status() == PrintConfigStatus.ACTIVE)
                .sorted(Comparator.comparingInt((PrintMethod m) -> m.spec().sortOrder()).thenComparing(PrintMethod::code))
                .map(m -> new Method(m.code(), m.spec().name(), m.spec().customerNote(), m.spec().maxColours(),
                        m.spec().whiteInk(), m.spec().minOrderQuantity(), m.spec().leadTimeDays(),
                        offers(m, active)))
                .toList();
        return new Facts(typeList, methodList);
    }

    /**
     * The guest-visible templates of each active type, in a stable order (product name, variant position, template
     * code), at most {@link #TEMPLATES_PER_TYPE} each. Four statements besides the resolution's, whatever the number.
     */
    private Map<UUID, List<Template>> templatesByType(List<PrintMethod> every, Map<UUID, PrintProductType> active) {
        List<PrintOptionService.TemplateRule> rules = options.activeTemplatesUnder(every).stream()
                .filter(r -> r.resolution().type() != null && active.containsKey(r.resolution().type().id()))
                .toList();
        if (rules.isEmpty()) {
            return Map.of();
        }
        Map<UUID, VariantJpaEntity> variantById = variants.findAllById(
                        rules.stream().map(PrintOptionService.TemplateRule::variantId).collect(Collectors.toSet()))
                .stream().filter(VariantJpaEntity::isPublished)
                .collect(Collectors.toMap(VariantJpaEntity::getId, Function.identity()));
        Map<UUID, ProductJpaEntity> productById = products.findAllById(variantById.values().stream()
                        .map(VariantJpaEntity::getProductId).collect(Collectors.toSet()))
                .stream().filter(p -> p.getStatus() == ProductStatus.PUBLISHED)
                .collect(Collectors.toMap(ProductJpaEntity::getId, Function.identity()));
        List<PrintOptionService.TemplateRule> visible = rules.stream()
                .filter(r -> variantById.containsKey(r.variantId())
                        && productById.containsKey(variantById.get(r.variantId()).getProductId()))
                .sorted(Comparator.comparing((PrintOptionService.TemplateRule r) ->
                                productById.get(variantById.get(r.variantId()).getProductId()).getName())
                        .thenComparingInt(r -> variantById.get(r.variantId()).getPosition())
                        .thenComparing(r -> variantById.get(r.variantId()).getSku())
                        .thenComparing(PrintOptionService.TemplateRule::code))
                .toList();
        if (visible.isEmpty()) {
            return Map.of();
        }
        Set<UUID> templateIds = visible.stream().map(PrintOptionService.TemplateRule::templateId)
                .collect(Collectors.toSet());
        Map<UUID, List<Area>> areasByTemplate = new LinkedHashMap<>();
        for (PrintAreaJpaEntity row : areas.findByTemplateIdInOrderByTemplateIdAscSortOrderAsc(templateIds)) {
            areasByTemplate.computeIfAbsent(row.getTemplateId(), id -> new ArrayList<>())
                    .add(new Area(row.getCode(), row.getName(), row.getWidthMm(), row.getHeightMm(),
                            row.getShape() == null ? null : Objects.toString(row.getShape().get("type"), null)));
        }
        Map<UUID, List<Template>> byType = new LinkedHashMap<>();
        for (PrintOptionService.TemplateRule rule : visible) {
            List<Template> list = byType.computeIfAbsent(rule.resolution().type().id(), id -> new ArrayList<>());
            if (list.size() < TEMPLATES_PER_TYPE) {
                list.add(new Template(rule.name(), variantById.get(rule.variantId()).getName(),
                        List.copyOf(areasByTemplate.getOrDefault(rule.templateId(), List.of()))));
            }
        }
        return byType;
    }

    private static List<Offer> offers(PrintMethod method, Map<UUID, PrintProductType> active) {
        return method.cells().stream()
                .filter(cell -> active.containsKey(cell.printProductTypeId()))
                .sorted(Comparator.comparingInt((PrintMethodRule c) -> active.get(c.printProductTypeId()).sortOrder())
                        .thenComparing(c -> active.get(c.printProductTypeId()).code())
                        .thenComparing(PrintMethodRule::layout))
                .map(cell -> new Offer(active.get(cell.printProductTypeId()).code(), cell.layout(),
                        Objects.requireNonNullElse(cell.values().maxColours(), method.spec().maxColours()),
                        cell.values().frameWidthMm(), cell.values().frameHeightMm()))
                .toList();
    }
}
