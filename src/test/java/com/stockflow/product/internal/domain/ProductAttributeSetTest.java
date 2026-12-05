package com.stockflow.product.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.product.api.ProductStatus;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.stockflow.common.error.ErrorCode.ATTRIBUTE_IN_USE;
import static com.stockflow.common.error.ErrorCode.INVALID_PRODUCT_STATUS_TRANSITION;
import static com.stockflow.common.error.ErrorCode.PRODUCT_AXES_LOCKED;
import static com.stockflow.common.error.ErrorCode.VALIDATION_FAILED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductAttributeSetTest {

    private static final AttributeDetails DETAILS = new AttributeDetails("x", null, false, false, 0);

    private final Attribute CAPACITY = attribute("CAPACITY", AttributeDataType.SELECT);
    private final Attribute COLOR = attribute("COLOR", AttributeDataType.COLOR);
    private final Attribute MATERIAL = attribute("MATERIAL", AttributeDataType.SELECT);
    private final Attribute FEATURES = attribute("FEATURES", AttributeDataType.MULTISELECT);
    private final Attribute NOTE = attribute("NOTE", AttributeDataType.TEXT);
    private final Attribute WEIGHT = attribute("WEIGHT", AttributeDataType.NUMBER);
    private final Attribute RECYCLABLE = attribute("RECYCLABLE", AttributeDataType.BOOLEAN);

    private final UUID OZ12 = value(CAPACITY, "12OZ");
    private final UUID OZ16 = value(CAPACITY, "16OZ");
    private final UUID CLEAR = colorValue(COLOR, "CLEAR");
    private final UUID PET = value(MATERIAL, "PET");
    private final UUID KRAFT = value(MATERIAL, "KRAFT");
    private final UUID BAMBOO = value(MATERIAL, "BAMBOO");
    private final UUID LID = value(FEATURES, "LID");
    private final UUID STRAW = value(FEATURES, "STRAW");

    @Test
    void aDraftProductGetsItsAxesAndOptions() {
        var set = draft();
        set.replaceAxes(List.of(new AxisSpec(CAPACITY.id(), 0, List.of(OZ12, OZ16)),
                new AxisSpec(COLOR.id(), 1, List.of(CLEAR))), dictionary(), Set.of(), ids());
        assertThat(set.axes()).extracting(ProductAxis::attributeId).containsExactly(CAPACITY.id(), COLOR.id());
        assertThat(set.axes().getFirst().options()).extracting(AxisOption::valueId).containsExactlyInAnyOrder(OZ12, OZ16);
    }

    @Test
    void axesAreOrderedBySortOrder() {
        var set = draft();
        set.replaceAxes(List.of(new AxisSpec(CAPACITY.id(), 2, List.of(OZ12)),
                new AxisSpec(COLOR.id(), 1, List.of(CLEAR))), dictionary(), Set.of(), ids());
        assertThat(set.axes()).extracting(ProductAxis::attributeId).containsExactly(COLOR.id(), CAPACITY.id());
    }

    @Test
    void addingOrRemovingAnAxisIsLockedOnceTheProductLeftDraft() {
        var set = published(axis(CAPACITY, OZ12));
        assertCode(() -> set.replaceAxes(List.of(spec(CAPACITY, OZ12), spec(COLOR, CLEAR)), dictionary(), Set.of(), ids()),
                PRODUCT_AXES_LOCKED);
        assertCode(() -> set.replaceAxes(List.of(), dictionary(), Set.of(), ids()), PRODUCT_AXES_LOCKED);
    }

    @Test
    void noAxisCanBeAddedOnceVariantsUseOptions() {
        var set = draft(axis(CAPACITY, OZ12));
        assertCode(() -> set.replaceAxes(List.of(spec(CAPACITY, OZ12), spec(COLOR, CLEAR)), dictionary(), Set.of(OZ12), ids()),
                PRODUCT_AXES_LOCKED);
        assertThat(set.axes()).hasSize(1);
        set.replaceAxes(List.of(spec(CAPACITY, OZ12, OZ16)), dictionary(), Set.of(OZ12), ids());
        assertThat(set.axes().getFirst().options()).hasSize(2);
        // with no variant using an option, a draft may still gain an axis
        set.replaceAxes(List.of(spec(CAPACITY, OZ12, OZ16), spec(COLOR, CLEAR)), dictionary(), Set.of(), ids());
        assertThat(set.axes()).hasSize(2);
    }

    @Test
    void aPublishedProductMayGainAnOptionAndReorder() {
        var set = published(axis(CAPACITY, OZ12));
        set.replaceAxes(List.of(new AxisSpec(CAPACITY.id(), 5, List.of(OZ12, OZ16))), dictionary(), Set.of(), ids());
        assertThat(set.axes().getFirst().options()).extracting(AxisOption::valueId).containsExactly(OZ12, OZ16);
        assertThat(set.axes().getFirst().sortOrder()).isEqualTo(5);
    }

    @Test
    void aDiscontinuedProductAcceptsNoChange() {
        // Every status but DISCONTINUED is maintained (kltn-docs 01 §4.6 step 2, chốt lại 2026-12-04, vòng đời mới).
        for (var status : List.of(ProductStatus.DISCONTINUED)) {
            var set = new ProductAttributeSet(Identifiers.newId(), status, List.of(axis(CAPACITY, OZ12)), List.of());
            assertCode(() -> set.replaceAxes(List.of(spec(CAPACITY, OZ12)), dictionary(), Set.of(), ids()),
                    INVALID_PRODUCT_STATUS_TRANSITION);
            assertCode(() -> set.replaceDescriptives(List.of(), dictionary(), ids()), INVALID_PRODUCT_STATUS_TRANSITION);
        }
    }

    @Test
    void theInUseMessageNamesTheValueByCode() {
        var set = draft(axis(CAPACITY, OZ12, OZ16));
        assertThatThrownBy(() -> set.replaceAxes(List.of(spec(CAPACITY, OZ16)), dictionary(), Set.of(OZ12), ids()))
                .hasMessageContaining("12OZ").hasMessageNotContaining(OZ12.toString());
    }

    @Test
    void removingAWholeAxisWhoseOptionAVariantUsesIsRefused() {
        var set = draft(axis(CAPACITY, OZ12));
        assertCode(() -> set.replaceAxes(List.of(), dictionary(), Set.of(OZ12), ids()), ATTRIBUTE_IN_USE);
        assertThat(set.axes()).singleElement().satisfies(a ->
                assertThat(a.options()).extracting(AxisOption::valueId).containsExactly(OZ12));
    }

    @Test
    void removingAnOptionAVariantUsesIsRefused() {
        var set = draft(axis(CAPACITY, OZ12, OZ16));
        assertCode(() -> set.replaceAxes(List.of(spec(CAPACITY, OZ16)), dictionary(), Set.of(OZ12), ids()), ATTRIBUTE_IN_USE);
        assertThat(set.axes().getFirst().options()).hasSize(2);
    }

    @Test
    void removingAnOptionNoVariantUsesIsAllowed() {
        var set = draft(axis(CAPACITY, OZ12, OZ16));
        set.replaceAxes(List.of(spec(CAPACITY, OZ16)), dictionary(), Set.of(OZ16), ids());
        assertThat(set.axes().getFirst().options()).extracting(AxisOption::valueId).containsExactly(OZ16);
    }

    @Test
    void axisRules() {
        var d = dictionary();
        var set = draft();
        assertCode(() -> set.replaceAxes(List.of(spec(NOTE)), d, Set.of(), ids()), VALIDATION_FAILED);
        assertCode(() -> set.replaceAxes(List.of(spec(FEATURES, LID)), d, Set.of(), ids()), VALIDATION_FAILED);
        assertCode(() -> set.replaceAxes(List.of(spec(CAPACITY)), d, Set.of(), ids()), VALIDATION_FAILED);
        assertCode(() -> set.replaceAxes(List.of(spec(CAPACITY, OZ12), spec(CAPACITY, OZ16)), d, Set.of(), ids()),
                VALIDATION_FAILED);
        assertCode(() -> set.replaceAxes(List.of(spec(CAPACITY, OZ12, OZ12)), d, Set.of(), ids()), VALIDATION_FAILED);
        assertCode(() -> set.replaceAxes(List.of(spec(CAPACITY, PET)), d, Set.of(), ids()), VALIDATION_FAILED);

        var inactiveAttribute = new Attribute(COLOR.id(), "COLOR", AttributeDataType.COLOR, DETAILS, false, 0, COLOR.values());
        assertCode(() -> set.replaceAxes(List.of(spec(COLOR, CLEAR)), Map.of(COLOR.id(), inactiveAttribute), Set.of(), ids()),
                VALIDATION_FAILED);
        var inactiveValue = withInactiveValue(CAPACITY, OZ16);
        assertCode(() -> set.replaceAxes(List.of(spec(CAPACITY, OZ12, OZ16)), Map.of(CAPACITY.id(), inactiveValue), Set.of(), ids()),
                VALIDATION_FAILED);
    }

    @Test
    void anInactiveAttributeOrValueMayStay() {
        var set = draft(axis(CAPACITY, OZ12));
        var inactive = new Attribute(CAPACITY.id(), "CAPACITY", AttributeDataType.SELECT, DETAILS, false, 0,
                withInactiveValue(CAPACITY, OZ12).values());
        assertThatCode(() -> set.replaceAxes(List.of(spec(CAPACITY, OZ12)), Map.of(CAPACITY.id(), inactive), Set.of(), ids()))
                .doesNotThrowAnyException();
    }

    @Test
    void anAttributeCannotBeInBothRoles() {
        var set = draft();
        set.replaceDescriptives(List.of(new DescriptiveSpec(MATERIAL.id(), 0)), dictionary(), ids());
        assertThatThrownBy(() -> set.replaceAxes(List.of(spec(MATERIAL, PET)), dictionary(), Set.of(), ids()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(e.getMessage()).contains("MATERIAL");
                });
        var other = draft(axis(CAPACITY, OZ12));
        assertCode(() -> other.replaceDescriptives(
                List.of(new DescriptiveSpec(CAPACITY.id(), 0)), dictionary(), ids()),
                VALIDATION_FAILED);
    }

    /** kltn-docs 13 chốt lại 2026-12-04: the product declares the attributes, each variant holds its values. */
    @Test
    void descriptiveValuesFollowTheType() {
        var d = dictionary();
        var set = draft();
        set.replaceDescriptives(List.of(decl(MATERIAL), decl(COLOR), decl(FEATURES), decl(NOTE), decl(WEIGHT),
                decl(RECYCLABLE)), d, ids());
        // SELECT / COLOR: exactly one value
        assertThat(values(set, sel(MATERIAL, PET)).get(MATERIAL.id())).hasSize(1);
        assertCode(() -> values(set, sel(MATERIAL, PET, KRAFT)), VALIDATION_FAILED);
        assertCode(() -> values(set, sel(MATERIAL)), VALIDATION_FAILED);
        values(set, sel(COLOR, CLEAR));
        // MULTISELECT: one or more
        assertThat(values(set, sel(FEATURES, LID, STRAW)).get(FEATURES.id())).hasSize(2);
        assertCode(() -> values(set, sel(FEATURES)), VALIDATION_FAILED);
        // a value must belong to the attribute
        assertCode(() -> values(set, sel(MATERIAL, LID)), VALIDATION_FAILED);
        // TEXT
        values(set, new DescriptiveValueSpec(NOTE.id(), List.of(), "hello", null, null));
        assertCode(() -> values(set, new DescriptiveValueSpec(NOTE.id(), List.of(), "  ", null, null)), VALIDATION_FAILED);
        assertCode(() -> values(set, new DescriptiveValueSpec(NOTE.id(), List.of(), null, null, null)), VALIDATION_FAILED);
        // NUMBER
        values(set, new DescriptiveValueSpec(WEIGHT.id(), List.of(), null, BigDecimal.TEN, null));
        assertCode(() -> values(set, new DescriptiveValueSpec(WEIGHT.id(), List.of(), null, null, null)), VALIDATION_FAILED);
        // BOOLEAN
        values(set, new DescriptiveValueSpec(RECYCLABLE.id(), List.of(), null, null, true));
        assertCode(() -> values(set, new DescriptiveValueSpec(RECYCLABLE.id(), List.of(PET), null, null, true)),
                VALIDATION_FAILED);
        assertCode(() -> values(set, new DescriptiveValueSpec(RECYCLABLE.id(), List.of(), null, null, null)),
                VALIDATION_FAILED);
        // a foreign field on any type
        assertCode(() -> values(set, new DescriptiveValueSpec(MATERIAL.id(), List.of(PET), "t", null, null)),
                VALIDATION_FAILED);
        assertCode(() -> values(set, new DescriptiveValueSpec(NOTE.id(), List.of(), "t", BigDecimal.ONE, null)),
                VALIDATION_FAILED);
        assertCode(() -> values(set, new DescriptiveValueSpec(WEIGHT.id(), List.of(), "t", BigDecimal.ONE, null)),
                VALIDATION_FAILED);
        assertCode(() -> values(set, new DescriptiveValueSpec(RECYCLABLE.id(), List.of(), null, BigDecimal.ONE, true)),
                VALIDATION_FAILED);
        // a declared attribute left out has no value
        assertThat(values(set, sel(MATERIAL, PET))).containsOnlyKeys(MATERIAL.id());
    }

    @Test
    void descriptiveRulesAboutAttributeIdentity() {
        var d = dictionary();
        var set = draft();
        assertCode(() -> set.replaceDescriptives(List.of(decl(MATERIAL), decl(MATERIAL)), d, ids()), VALIDATION_FAILED);
        assertCode(() -> set.replaceDescriptives(List.of(decl(attribute("GHOST", AttributeDataType.SELECT))), d, ids()),
                ErrorCode.ATTRIBUTE_NOT_FOUND);
        set.replaceDescriptives(List.of(decl(MATERIAL)), d, ids());
        assertCode(() -> values(set, sel(MATERIAL, PET), sel(MATERIAL, KRAFT)), VALIDATION_FAILED);
        assertCode(() -> values(set, new DescriptiveValueSpec(NOTE.id(), List.of(), "x", null, null)), VALIDATION_FAILED);
        var pending = new ProductAttributeSet(Identifiers.newId(), ProductStatus.DISCONTINUED, List.of(),
                set.descriptives());
        assertCode(() -> values(pending, sel(MATERIAL, PET)), ErrorCode.INVALID_PRODUCT_STATUS_TRANSITION);
    }

    @Test
    void keptEntriesKeepTheirIds() {
        var set = draft(axis(CAPACITY, OZ12));
        UUID axisId = set.axes().getFirst().id();
        UUID optionId = set.axes().getFirst().options().getFirst().id();
        set.replaceAxes(List.of(spec(CAPACITY, OZ12, OZ16)), dictionary(), Set.of(), ids());
        assertThat(set.axes().getFirst().id()).isEqualTo(axisId);
        assertThat(set.axes().getFirst().options().getFirst().id()).isEqualTo(optionId);
        assertThat(set.axes().getFirst().options().getLast().id()).isNotIn(axisId, optionId);

        UUID materialId = Identifiers.newId();
        var withDescriptives = new ProductAttributeSet(Identifiers.newId(), ProductStatus.DRAFT, List.of(), List.of(
                new DescriptiveAttribute(materialId, MATERIAL.id(), 0),
                new DescriptiveAttribute(Identifiers.newId(), NOTE.id(), 1),
                new DescriptiveAttribute(Identifiers.newId(), FEATURES.id(), 2)));
        withDescriptives.replaceDescriptives(List.of(decl(MATERIAL), decl(NOTE), decl(FEATURES)), dictionary(), ids());
        assertThat(withDescriptives.descriptives().get(0).id()).isEqualTo(materialId);

        UUID selectRow = Identifiers.newId();
        UUID textRow = Identifiers.newId();
        UUID lidRow = Identifiers.newId();
        var after = withDescriptives.variantValues(List.of(
                sel(MATERIAL, BAMBOO),
                new DescriptiveValueSpec(NOTE.id(), List.of(), "new", null, null),
                sel(FEATURES, LID, STRAW)), dictionary(), Map.of(
                MATERIAL.id(), List.of(new DescriptiveValue(selectRow, KRAFT, null, null, null)),
                NOTE.id(), List.of(new DescriptiveValue(textRow, null, "old", null, null)),
                FEATURES.id(), List.of(new DescriptiveValue(lidRow, LID, null, null, null))), ids());
        assertThat(after.get(MATERIAL.id()).getFirst().id()).isEqualTo(selectRow);
        assertThat(after.get(MATERIAL.id()).getFirst().valueId()).isEqualTo(BAMBOO);
        assertThat(after.get(NOTE.id()).getFirst().id()).isEqualTo(textRow);
        assertThat(after.get(NOTE.id()).getFirst().text()).isEqualTo("new");
        assertThat(after.get(FEATURES.id()).getFirst().id()).isEqualTo(lidRow);
        assertThat(after.get(FEATURES.id())).hasSize(2);
    }

    // ---- fixtures ----

    private ProductAttributeSet draft(ProductAxis... axes) {
        return new ProductAttributeSet(Identifiers.newId(), ProductStatus.DRAFT, List.of(axes), List.of());
    }

    private ProductAttributeSet published(ProductAxis... axes) {
        return new ProductAttributeSet(Identifiers.newId(), ProductStatus.PUBLISHED, List.of(axes), List.of());
    }

    private static ProductAxis axis(Attribute attribute, UUID... valueIds) {
        List<AxisOption> options = new ArrayList<>();
        for (UUID v : valueIds) {
            options.add(new AxisOption(Identifiers.newId(), v));
        }
        return new ProductAxis(Identifiers.newId(), attribute.id(), 0, options);
    }

    private static AxisSpec spec(Attribute attribute, UUID... valueIds) {
        return new AxisSpec(attribute.id(), 0, List.of(valueIds));
    }

    private static DescriptiveSpec decl(Attribute attribute) {
        return new DescriptiveSpec(attribute.id(), 0);
    }

    private static DescriptiveValueSpec sel(Attribute attribute, UUID... valueIds) {
        return new DescriptiveValueSpec(attribute.id(), List.of(valueIds), null, null, null);
    }

    private Map<UUID, List<DescriptiveValue>> values(ProductAttributeSet set, DescriptiveValueSpec... specs) {
        return set.variantValues(List.of(specs), dictionary(), Map.of(), ids());
    }

    private Map<UUID, Attribute> dictionary() {
        Map<UUID, Attribute> map = new HashMap<>();
        for (Attribute a : List.of(CAPACITY, COLOR, MATERIAL, FEATURES, NOTE, WEIGHT, RECYCLABLE)) {
            map.put(a.id(), a);
        }
        return map;
    }

    private static Supplier<UUID> ids() {
        return Identifiers::newId;
    }

    private static Attribute attribute(String code, AttributeDataType type) {
        return Attribute.create(Identifiers.newId(), code, type, DETAILS);
    }

    private static UUID value(Attribute attribute, String code) {
        return attribute.addValue(Identifiers.newId(), code, new AttributeValueDetails(code, null, null, 0)).id();
    }

    private static UUID colorValue(Attribute attribute, String code) {
        return attribute.addValue(Identifiers.newId(), code, new AttributeValueDetails(code, null, "#FFFFFF", 0)).id();
    }

    /** A copy of the attribute whose given value is deactivated. */
    private static Attribute withInactiveValue(Attribute source, UUID valueId) {
        List<AttributeValue> values = source.values().stream()
                .map(v -> v.id().equals(valueId)
                        ? new AttributeValue(v.id(), v.code(), v.details(), false, 0)
                        : v)
                .toList();
        return new Attribute(source.id(), source.code(), source.dataType(), source.details(), true, 0, values);
    }

    private static void assertCode(ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(code));
    }
}
