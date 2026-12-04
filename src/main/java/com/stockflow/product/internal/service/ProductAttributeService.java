package com.stockflow.product.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.product.internal.domain.Attribute;
import com.stockflow.product.internal.domain.AttributeDataType;
import com.stockflow.product.internal.domain.AttributeRepository;
import com.stockflow.product.internal.domain.AttributeValue;
import com.stockflow.product.internal.domain.AxisOption;
import com.stockflow.product.internal.domain.AxisSpec;
import com.stockflow.product.internal.domain.DescriptiveAttribute;
import com.stockflow.product.internal.domain.DescriptiveSpec;
import com.stockflow.product.internal.domain.DescriptiveValueSpec;
import com.stockflow.product.internal.domain.DescriptiveValue;
import com.stockflow.product.internal.domain.Product;
import com.stockflow.product.internal.domain.ProductAttributeSet;
import com.stockflow.product.internal.domain.ProductAttributeSetRepository;
import com.stockflow.product.internal.domain.ProductAxis;
import com.stockflow.product.internal.domain.ProductChangeType;
import com.stockflow.product.internal.domain.ProductId;
import com.stockflow.product.internal.domain.ProductRepository;
import com.stockflow.product.internal.repository.ProductChangeLogRepository;
import com.stockflow.product.internal.repository.VariantDescriptiveValueRepository;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.product.api.ProductStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * A product's variant axes and descriptive attributes (WBS 3.1.2), and each variant's values of those
 * descriptive attributes (kltn-docs 13 chốt lại 2026-12-04: the product declares them, a variant holds
 * its own values). The rules live in
 * {@link ProductAttributeSet}; this service finds the pieces, runs the aggregate and shows the result.
 *
 * <p>Both writes take the product's row lock first. The set is stored as replaced rows, so two
 * overlapping replacements would otherwise each diff against the same committed rows and end in a
 * constraint or optimistic-lock error instead of one waiting for the other. The product row is the
 * natural lock because axes also depend on its status, which the lock keeps from changing underneath.</p>
 *
 * <p>An axis's options are shown in dictionary order (the value's sort order, then its code); the
 * order they were requested in is not stored.</p>
 *
 * <p>Every view, the read's and the writes', is built by {@link #view} from the aggregate plus the
 * dictionary: one path from storage to what the caller sees.</p>
 *
 * <p>A write that changes the set is written to the product's history ({@code product_change_log}) in
 * the same transaction, as a product {@code UPDATED} naming {@code axes} or {@code descriptiveAttributes}
 * (SCRUM-461); a variant's values, as {@code VARIANT_UPDATED} naming {@code descriptiveValues}. A
 * replacement that leaves things as they were records nothing, like an unchanged product update: they
 * are compared by what they say (attributes, order, values), not by their row ids.</p>
 */
@Service
@Transactional
public class ProductAttributeService {

    private final ProductRepository products;
    private final ProductAttributeSetRepository sets;
    private final AttributeRepository attributes;
    private final ProductChangeLogRepository history;
    private final VariantDescriptiveValueRepository variantValueRows;
    private final CurrentUserProvider users;

    public ProductAttributeService(ProductRepository products, ProductAttributeSetRepository sets,
                                   AttributeRepository attributes, ProductChangeLogRepository history,
                                   VariantDescriptiveValueRepository variantValueRows, CurrentUserProvider users) {
        this.products = products;
        this.sets = sets;
        this.attributes = attributes;
        this.history = history;
        this.variantValueRows = variantValueRows;
        this.users = users;
    }

    public record ProductAttributesView(UUID productId, List<AxisView> axes, List<DescriptiveView> descriptives) {
    }

    public record AxisView(UUID attributeId, String code, String name, AttributeDataType dataType, int sortOrder,
                           List<OptionView> options) {
    }

    public record OptionView(UUID valueId, String code, String label, String hexColor, BigDecimal valueNumber,
                             boolean active, boolean usedByVariant) {
    }

    public record DescriptiveView(UUID attributeId, String code, String name, AttributeDataType dataType, String unit,
                                  int sortOrder, List<ValueRef> values, String text, BigDecimal number, Boolean bool) {
    }

    public record ValueRef(UUID valueId, String code, String label, boolean active) {
    }

    @Transactional(readOnly = true)
    public ProductAttributesView get(UUID productId) {
        Product product = products.findById(new ProductId(productId)).orElseThrow(() -> notFound(productId));
        ProductAttributeSet set = sets.load(productId, product.status());
        return view(set, dictionaryFor(set, Set.of()), sets.valueIdsUsedByVariants(productId));
    }

    @Auditable(action = AuditAction.UPDATE, resourceType = "product-attributes", resourceId = "#productId")
    public ProductAttributesView replaceAxes(UUID productId, List<AxisSpec> axes) {
        return writeAxes(productId, axes, true);
    }

    /**
     * {@link #replaceAxes} without its audit entry or its history entry: called by product creation,
     * inside its transaction, whose own CREATE entries already cover the axes the product is born with.
     */
    public ProductAttributesView defineAxes(UUID productId, List<AxisSpec> axes) {
        return writeAxes(productId, axes, false);
    }

    private ProductAttributesView writeAxes(UUID productId, List<AxisSpec> axes, boolean recorded) {
        Product product = lock(productId);
        ProductAttributeSet set = sets.load(productId, product.status());
        Map<UUID, Attribute> dictionary = dictionaryFor(set,
                axes.stream().map(AxisSpec::attributeId).collect(Collectors.toSet()));
        Set<UUID> used = sets.valueIdsUsedByVariants(productId);
        Set<AxisShape> before = axesOf(set);
        set.replaceAxes(axes, dictionary, used, Identifiers::newId);
        ProductAttributeSet saved = sets.save(set);
        if (recorded) {
            recordIfChanged(productId, before, axesOf(saved), "axes");
        }
        return view(saved, dictionary, used);
    }

    @Auditable(action = AuditAction.UPDATE, resourceType = "product-attributes", resourceId = "#productId")
    public ProductAttributesView replaceDescriptives(UUID productId, List<DescriptiveSpec> descriptives) {
        Product product = lock(productId);
        ProductAttributeSet set = sets.load(productId, product.status());
        Map<UUID, Attribute> dictionary = dictionaryFor(set,
                descriptives.stream().map(DescriptiveSpec::attributeId).collect(Collectors.toSet()));
        Set<DescriptiveShape> before = descriptivesOf(set);
        set.replaceDescriptives(descriptives, dictionary, Identifiers::newId);
        ProductAttributeSet saved = sets.save(set);
        recordIfChanged(productId, before, descriptivesOf(saved), "descriptiveAttributes");
        return view(saved, dictionary, sets.valueIdsUsedByVariants(productId));
    }

    private void recordIfChanged(UUID productId, Object before, Object after, String field) {
        if (!before.equals(after)) {
            history.record(productId, ProductChangeType.UPDATED, null, null, null, null, List.of(field));
        }
    }

    /** What an axis says. Options as a set: their order is the dictionary's, never stored. */
    private record AxisShape(UUID attributeId, int sortOrder, Set<UUID> valueIds) {
    }

    private record DescriptiveShape(UUID attributeId, int sortOrder) {
    }

    /** A number compares by value: {@code 12.5} read back from a numeric column may come as {@code 12.50}. */
    private record ValueShape(UUID valueId, String text, BigDecimal number, Boolean bool) {
    }

    private static Set<AxisShape> axesOf(ProductAttributeSet set) {
        return set.axes().stream().map(a -> new AxisShape(a.attributeId(), a.sortOrder(),
                a.options().stream().map(AxisOption::valueId).collect(Collectors.toSet()))).collect(Collectors.toSet());
    }

    private static Set<DescriptiveShape> descriptivesOf(ProductAttributeSet set) {
        return set.descriptives().stream().map(d -> new DescriptiveShape(d.attributeId(), d.sortOrder()))
                .collect(Collectors.toSet());
    }

    /** What a variant's values say, by attribute id, without their row ids. */
    private static Map<UUID, Set<ValueShape>> valuesOf(Map<UUID, List<DescriptiveValue>> values) {
        return values.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().stream()
                .map(v -> new ValueShape(v.valueId(), v.text(),
                        v.number() == null ? null : v.number().stripTrailingZeros(), v.bool()))
                .collect(Collectors.toSet())));
    }

    /* ── A variant's values of the declared descriptive attributes (kltn-docs 13 chốt lại 2026-12-04) ─────── */

    /** The product's declared descriptive attributes, in order, each with the variant's value (empty when none). */
    @Transactional(readOnly = true)
    public List<DescriptiveView> variantValues(UUID productId, UUID variantId) {
        Product product = products.findById(new ProductId(productId)).orElseThrow(() -> notFound(productId));
        requireVariant(productId, variantId);
        ProductAttributeSet set = sets.load(productId, product.status());
        return variantView(set, dictionaryFor(set, Set.of()),
                variantValueRows.load(List.of(variantId)).getOrDefault(variantId, Map.of()));
    }

    /**
     * Several variants' views in two statements whatever their number (the storefront's product page): variant id →
     * the declared attributes with that variant's values.
     */
    @Transactional(readOnly = true)
    public Map<UUID, List<DescriptiveView>> variantValues(UUID productId, ProductStatus status,
                                                         Collection<UUID> variantIds) {
        ProductAttributeSet set = sets.load(productId, status);
        Map<UUID, Attribute> dictionary = dictionaryFor(set, Set.of());
        var rows = variantValueRows.load(variantIds);
        Map<UUID, List<DescriptiveView>> views = new HashMap<>();
        for (UUID variantId : variantIds) {
            views.put(variantId, variantView(set, dictionary, rows.getOrDefault(variantId, Map.of())));
        }
        return views;
    }

    /** Makes one variant's values exactly {@code specs}: a declared attribute left out has no value on it. */
    @Auditable(action = AuditAction.UPDATE, resourceType = "variant-descriptive-values", resourceId = "#variantId")
    public List<DescriptiveView> replaceVariantValues(UUID productId, UUID variantId,
                                                      List<DescriptiveValueSpec> specs) {
        Product product = lock(productId);
        requireVariant(productId, variantId);
        ProductAttributeSet set = sets.load(productId, product.status());
        Map<UUID, Attribute> dictionary = dictionaryFor(set,
                specs.stream().map(DescriptiveValueSpec::attributeId).collect(Collectors.toSet()));
        return variantView(set, dictionary, writeVariant(set, dictionary, variantId, specs));
    }

    /**
     * "Áp dụng cho mọi quy cách": the same values on every variant of the product that is not OBSOLETE (an obsolete
     * variant is off sale for good; its values stay as they were).
     *
     * @return how many variants were written
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "variant-descriptive-values", resourceId = "#productId")
    public int applyToAllVariants(UUID productId, List<DescriptiveValueSpec> specs) {
        Product product = lock(productId);
        ProductAttributeSet set = sets.load(productId, product.status());
        Map<UUID, Attribute> dictionary = dictionaryFor(set,
                specs.stream().map(DescriptiveValueSpec::attributeId).collect(Collectors.toSet()));
        List<UUID> variants = variantValueRows.liveVariants(productId);
        for (UUID variantId : variants) {
            writeVariant(set, dictionary, variantId, specs);
        }
        return variants.size();
    }

    private Map<UUID, List<DescriptiveValue>> writeVariant(ProductAttributeSet set, Map<UUID, Attribute> dictionary,
                                                          UUID variantId, List<DescriptiveValueSpec> specs) {
        Map<UUID, List<DescriptiveValue>> before =
                variantValueRows.load(List.of(variantId)).getOrDefault(variantId, Map.of());
        Map<UUID, List<DescriptiveValue>> after = set.variantValues(specs, dictionary, before, Identifiers::newId);
        if (valuesOf(before).equals(valuesOf(after))) {
            return after;
        }
        Map<UUID, UUID> rowOf = set.descriptives().stream()
                .collect(Collectors.toMap(DescriptiveAttribute::attributeId, DescriptiveAttribute::id));
        Map<UUID, List<DescriptiveValue>> byRow = new HashMap<>();
        after.forEach((attributeId, values) -> byRow.put(rowOf.get(attributeId), values));
        variantValueRows.replace(variantId, byRow, users.current().map(u -> u.userId().toString()).orElse(null));
        history.record(set.productId(), ProductChangeType.VARIANT_UPDATED, variantId, null, null, null,
                List.of("descriptiveValues"));
        return after;
    }

    private void requireVariant(UUID productId, UUID variantId) {
        if (!variantValueRows.belongs(productId, variantId)) {
            throw new BusinessException(ErrorCode.VARIANT_NOT_FOUND, "No variant " + variantId + " of " + productId);
        }
    }

    private Product lock(UUID productId) {
        return products.findForUpdate(new ProductId(productId)).orElseThrow(() -> notFound(productId));
    }

    /**
     * One query for the attributes the set holds plus those requested. An id that is not found is
     * left out of the map; the aggregate answers ATTRIBUTE_NOT_FOUND for a requested one, so that
     * message is written in one place.
     */
    private Map<UUID, Attribute> dictionaryFor(ProductAttributeSet set, Set<UUID> requested) {
        Set<UUID> ids = new HashSet<>(requested);
        set.axes().forEach(a -> ids.add(a.attributeId()));
        set.descriptives().forEach(d -> ids.add(d.attributeId()));
        if (ids.isEmpty()) {
            return Map.of();
        }
        return attributes.findAllById(ids).stream().collect(Collectors.toMap(Attribute::id, Function.identity()));
    }

    private static BusinessException notFound(UUID productId) {
        return new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "No product " + productId);
    }

    private static ProductAttributesView view(ProductAttributeSet set, Map<UUID, Attribute> dictionary,
                                              Set<UUID> usedByVariants) {
        return new ProductAttributesView(set.productId(),
                set.axes().stream().map(a -> axisView(a, dictionary.get(a.attributeId()), usedByVariants)).toList(),
                set.descriptives().stream().map(d -> descriptiveView(d, dictionary.get(d.attributeId()), List.of()))
                        .toList());
    }

    private static AxisView axisView(ProductAxis axis, Attribute attribute, Set<UUID> usedByVariants) {
        Map<UUID, AttributeValue> values = byId(attribute);
        // The dictionary decides the order; the stored rows have none (see AxisSpec).
        List<OptionView> options = axis.options().stream().map(o -> values.get(o.valueId()))
                .sorted(AttributeValue.DICTIONARY_ORDER)
                .map(v -> new OptionView(v.id(), v.code(), v.details().label(), v.details().hexColor(),
                        v.details().valueNumber(), v.active(), usedByVariants.contains(v.id())))
                .toList();
        return new AxisView(attribute.id(), attribute.code(), attribute.details().name(), attribute.dataType(),
                axis.sortOrder(), options);
    }

    /** A declared attribute with {@code values} (a variant's; none for the product's own declaration). */
    private static DescriptiveView descriptiveView(DescriptiveAttribute d, Attribute attribute,
                                                   List<DescriptiveValue> held) {
        Map<UUID, AttributeValue> values = byId(attribute);
        List<ValueRef> refs = held.stream().filter(v -> v.valueId() != null).map(v -> {
            AttributeValue value = values.get(v.valueId());
            return new ValueRef(value.id(), value.code(), value.details().label(), value.active());
        }).toList();
        DescriptiveValue scalar = held.stream().filter(v -> v.valueId() == null).findFirst().orElse(null);
        return new DescriptiveView(attribute.id(), attribute.code(), attribute.details().name(), attribute.dataType(),
                attribute.details().unit(), d.sortOrder(), refs,
                scalar == null ? null : scalar.text(), scalar == null ? null : scalar.number(),
                scalar == null ? null : scalar.bool());
    }

    private static List<DescriptiveView> variantView(ProductAttributeSet set, Map<UUID, Attribute> dictionary,
                                                     Map<UUID, List<DescriptiveValue>> values) {
        return set.descriptives().stream().map(d -> descriptiveView(d, dictionary.get(d.attributeId()),
                values.getOrDefault(d.attributeId(), List.of()))).toList();
    }

    private static Map<UUID, AttributeValue> byId(Attribute attribute) {
        return attribute.values().stream().collect(Collectors.toMap(AttributeValue::id, Function.identity()));
    }
}
