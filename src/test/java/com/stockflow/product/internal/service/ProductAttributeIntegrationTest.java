package com.stockflow.product.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.DataScope;
import com.stockflow.product.api.CreateProductCommand;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.TaxClass;
import com.stockflow.product.internal.domain.AttributeValueDetails;
import com.stockflow.product.internal.domain.AxisSpec;
import com.stockflow.product.internal.domain.DescriptiveSpec;
import com.stockflow.product.internal.domain.DescriptiveValueSpec;
import com.stockflow.product.internal.service.ProductAttributeService.AxisView;
import com.stockflow.product.internal.service.ProductAttributeService.DescriptiveView;
import com.stockflow.product.internal.service.ProductAttributeService.OptionView;
import com.stockflow.product.internal.service.ProductAttributeService.ProductAttributesView;
import com.stockflow.product.internal.service.ProductAttributeService.ValueRef;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.stockflow.support.DemoData.PRODUCT_BOX;
import static com.stockflow.support.DemoData.demoId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.when;

/** A product's axes and descriptive attributes through the service, on Postgres with the demo seed. Every test rolls back. */
@IntegrationTest
@Import(PostgresContainer.class)
@Transactional
class ProductAttributeIntegrationTest {

    private static final UUID COLOR = demoId("demo:attr:COLOR");
    private static final UUID GREY = demoId("demo:val:COLOR:GREY");
    private static final UUID BLUE = demoId("demo:cups:attribute-value:COLOR:BLUE");
    /** The demo's LENGTH has no value since the furniture left (V20261206000100): a test adds the one it needs. */
    private static final UUID LENGTH = demoId("demo:attr:LENGTH");
    private static final UUID MATERIAL = demoId("demo:attr:MATERIAL");
    private static final UUID PAPER = demoId("demo:cups:attribute-value:MATERIAL:PAPER");

    @Autowired ProductAttributeService service;
    @Autowired ProductVariantService variants;
    @Autowired ProductService products;
    @Autowired AttributeDictionaryService dictionary;
    @Autowired ProductTaxonomyService taxonomy;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean CurrentUserProvider users;

    private UUID user;

    @BeforeEach
    void actor() {
        user = ReferenceRows.user(entityManager);
        when(users.current()).thenReturn(Optional.of(new CurrentUser(user, "test-" + user, Set.of(), Set.of(),
                DataScope.ALL, Set.of())));
    }

    private UUID draftProduct() {
        String suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        // A product cannot be submitted without a category and a brand (BR-PRD-001).
        UUID category = taxonomy.createCategory("CAT-" + suffix, null,
                new ProductTaxonomyService.CategoryDetails("Ly", 0, null, null, null, true)).id();
        UUID brand = taxonomy.createBrand("BR-" + suffix, "Brand " + suffix, null).id();
        return products.create(new CreateProductCommand("ATTR-" + suffix, "Ten " + suffix, brand,
                category, null, null, TaxClass.STANDARD, List.of())).productId();
    }

    private static ErrorCode errorOf(Supplier<?> call) {
        try {
            call.get();
        } catch (BusinessException e) {
            return e.errorCode();
        }
        throw new AssertionError("expected a BusinessException");
    }

    private static AxisSpec axis(UUID attribute, int order, UUID... values) {
        return new AxisSpec(attribute, order, List.of(values));
    }

    private static DescriptiveSpec select(UUID attribute, int order, UUID ignored) {
        return new DescriptiveSpec(attribute, order);
    }

    private static DescriptiveValueSpec value(UUID attribute, UUID value) {
        return new DescriptiveValueSpec(attribute, List.of(value), null, null, null);
    }

    /** A length of 160 cm, rolled back with the test. */
    private UUID addLength160() {
        return dictionary.addValue(LENGTH, "160", new AttributeValueDetails("160 cm", new java.math.BigDecimal("160"),
                null, 0)).values().stream().filter(v -> v.code().equals("160")).findFirst().orElseThrow().id();
    }

    /** A second material next to the demo's PAPER, rolled back with the test. */
    private UUID addKraft() {
        return dictionary.addValue(MATERIAL, "KRAFT", new AttributeValueDetails("Giấy kraft", null, null, 1)).values()
                .stream().filter(v -> v.code().equals("KRAFT")).findFirst().orElseThrow().id();
    }

    private UUID addColor(String code, int sortOrder) {
        return dictionary.addValue(COLOR, code, new AttributeValueDetails(code, null, "#0000FF", sortOrder)).values()
                .stream().filter(v -> v.code().equals(code)).findFirst().orElseThrow().id();
    }

    @Test
    void optionsComeBackInDictionaryOrderWhateverTheRequestOrder() {
        UUID product = draftProduct();
        UUID late = addColor("ZZ_LATE", 90);
        UUID early = addColor("ZZ_EARLY", 80);
        UUID tieB = addColor("ZZ_TIE_B", 85);
        UUID tieA = addColor("ZZ_TIE_A", 85);

        ProductAttributesView asked = service.replaceAxes(product, List.of(axis(COLOR, 0, late, tieB, early, tieA)));
        assertThat(asked.axes().getFirst().options()).extracting(OptionView::code)
                .containsExactly("ZZ_EARLY", "ZZ_TIE_A", "ZZ_TIE_B", "ZZ_LATE");

        service.replaceAxes(product, List.of(axis(COLOR, 0, early, tieA, tieB, late)));
        entityManager.flush();
        entityManager.clear();
        assertThat(service.get(product).axes().getFirst().options()).extracting(OptionView::code)
                .containsExactly("ZZ_EARLY", "ZZ_TIE_A", "ZZ_TIE_B", "ZZ_LATE");
    }

    @Test
    void getShowsTheDemoBox() {
        ProductAttributesView view = service.get(PRODUCT_BOX);

        assertThat(view.productId()).isEqualTo(PRODUCT_BOX);
        assertThat(view.axes()).extracting(AxisView::code).containsExactly("COLOR", "MATERIAL");
        assertThat(view.axes().getFirst().options()).extracting(OptionView::code, OptionView::usedByVariant)
                .containsExactly(tuple("GREY", true), tuple("BLUE", true));
        assertThat(view.axes().getFirst().options()).extracting(OptionView::hexColor)
                .containsExactly("#8A8A8A", "#2F6FD0");
        assertThat(view.axes().get(1).options()).extracting(OptionView::code, OptionView::usedByVariant)
                .containsExactly(tuple("PAPER", true));
        assertThat(view.descriptives()).isEmpty();
    }

    @Test
    void aDraftProductTakesAxesAndDescriptives() {
        UUID product = draftProduct();
        assertThat(service.get(product).axes()).isEmpty();

        service.replaceAxes(product, List.of(axis(COLOR, 0, GREY), axis(LENGTH, 1, addLength160())));
        service.replaceDescriptives(product, List.of(select(MATERIAL, 0, PAPER)));
        entityManager.flush();
        entityManager.clear();

        ProductAttributesView view = service.get(product);
        assertThat(view.axes()).extracting(AxisView::code).containsExactly("COLOR", "LENGTH");
        assertThat(view.axes().get(1).options()).singleElement().satisfies(o ->
                assertThat(o.valueNumber()).isEqualByComparingTo("160"));
        assertThat(view.axes()).flatExtracting(AxisView::options).extracting(OptionView::usedByVariant)
                .containsOnly(false);
        assertThat(view.descriptives()).extracting(DescriptiveView::code).containsExactly("MATERIAL");
        assertThat(view.descriptives().getFirst().values()).as("values are each variant's own").isEmpty();
    }

    @Test
    void theBoxCanGainAnOptionButNotAnAxis() {
        UUID red = addColor("ZZ_RED", 2);

        ProductAttributesView grown = service.replaceAxes(PRODUCT_BOX,
                List.of(axis(COLOR, 0, GREY, BLUE, red), axis(MATERIAL, 1, PAPER)));
        assertThat(grown.axes().getFirst().options()).extracting(OptionView::code)
                .containsExactlyInAnyOrder("GREY", "BLUE", "ZZ_RED");

        UUID length = addLength160();
        assertThat(errorOf(() -> service.replaceAxes(PRODUCT_BOX,
                List.of(axis(COLOR, 0, GREY, BLUE), axis(MATERIAL, 1, PAPER), axis(LENGTH, 2, length)))))
                .isEqualTo(ErrorCode.PRODUCT_AXES_LOCKED);
    }

    @Test
    void removingTheBoxesUsedOptionIsRefused() {
        // GREY left out: a variant of the box is grey.
        assertThat(errorOf(() -> service.replaceAxes(PRODUCT_BOX,
                List.of(axis(COLOR, 0, BLUE), axis(MATERIAL, 1, PAPER))))).isEqualTo(ErrorCode.ATTRIBUTE_IN_USE);
    }

    @Test
    void unknownProductOrAttributeIsNotFound() {
        assertThat(errorOf(() -> service.get(UUID.randomUUID()))).isEqualTo(ErrorCode.PRODUCT_NOT_FOUND);
        assertThat(errorOf(() -> service.replaceAxes(UUID.randomUUID(), List.of()))).isEqualTo(ErrorCode.PRODUCT_NOT_FOUND);
        assertThat(errorOf(() -> service.replaceDescriptives(UUID.randomUUID(), List.of())))
                .isEqualTo(ErrorCode.PRODUCT_NOT_FOUND);

        UUID product = draftProduct();
        assertThat(errorOf(() -> service.replaceAxes(product, List.of(axis(UUID.randomUUID(), 0, GREY)))))
                .isEqualTo(ErrorCode.ATTRIBUTE_NOT_FOUND);
        assertThat(errorOf(() -> service.replaceDescriptives(product, List.of(select(UUID.randomUUID(), 0, PAPER)))))
                .isEqualTo(ErrorCode.ATTRIBUTE_NOT_FOUND);
    }

    @Test
    void aDiscontinuedProductAcceptsNoChange() {
        UUID product = draftProduct();
        products.discontinue(product, "End of line", products.findById(product).orElseThrow().version());

        assertThat(errorOf(() -> service.replaceDescriptives(product, List.of(select(MATERIAL, 0, PAPER)))))
                .isEqualTo(ErrorCode.INVALID_PRODUCT_STATUS_TRANSITION);
        assertThat(errorOf(() -> service.replaceAxes(product, List.of(axis(COLOR, 0, GREY)))))
                .isEqualTo(ErrorCode.INVALID_PRODUCT_STATUS_TRANSITION);
    }

    /** product UPDATED rows in the history, oldest first, each as its changed fields joined. */
    private List<String> updates(UUID product) {
        return jdbc.queryForList("""
                SELECT array_to_string(changed_fields, ',') FROM product.product_change_log
                WHERE product_id = ? AND change_type = 'UPDATED' ORDER BY occurred_at, id""", String.class, product);
    }

    @Test
    void aChangedSetIsWrittenToTheHistoryAndAnUnchangedOneIsNot() {
        UUID product = draftProduct();
        UUID kraft = addKraft();

        service.replaceAxes(product, List.of(axis(COLOR, 0, GREY)));
        service.replaceAxes(product, List.of(axis(COLOR, 0, GREY)));
        service.replaceAxes(product, List.of(axis(COLOR, 0, BLUE, GREY)));
        // The same axes again, the options in another order: nothing changed.
        service.replaceAxes(product, List.of(axis(COLOR, 0, GREY, BLUE)));
        service.replaceDescriptives(product, List.of(select(MATERIAL, 0, PAPER)));
        service.replaceDescriptives(product, List.of(select(MATERIAL, 0, PAPER)));
        service.replaceDescriptives(product, List.of(select(MATERIAL, 1, kraft)));

        assertThat(updates(product)).containsExactly("axes", "axes", "descriptiveAttributes", "descriptiveAttributes");
    }

    /** kltn-docs 13 chốt lại 2026-12-04: the product declares the attributes, each variant holds its own values. */
    @Test
    void eachVariantHoldsItsOwnValues() {
        UUID product = draftProduct();
        UUID kraft = addKraft();
        UUID first = jdbc.queryForObject("SELECT id FROM product.variants WHERE product_id = ? AND is_default",
                UUID.class, product);
        UUID second = variants.add(product, new ProductVariantService.NewVariant(
                "V2-" + product.toString().substring(0, 6), "Ly 16oz", null, null)).id();
        service.replaceDescriptives(product, List.of(select(MATERIAL, 0, null)));

        service.replaceVariantValues(product, first, List.of(value(MATERIAL, PAPER)));
        List<DescriptiveView> kraftView = service.replaceVariantValues(product, second, List.of(value(MATERIAL, kraft)));
        assertThat(kraftView.getFirst().values()).extracting(ValueRef::code).containsExactly("KRAFT");
        assertThat(service.variantValues(product, first).getFirst().values()).extracting(ValueRef::code)
                .containsExactly("PAPER");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM product.product_change_log WHERE product_id = ? AND change_type = 'VARIANT_UPDATED'
                AND 'descriptiveValues' = any(changed_fields)""", Long.class, product)).isEqualTo(2L);

        // Unchanged: nothing recorded. Applied to all: both variants hold it.
        service.replaceVariantValues(product, first, List.of(value(MATERIAL, PAPER)));
        assertThat(service.applyToAllVariants(product, List.of(value(MATERIAL, PAPER)))).isEqualTo(2);
        assertThat(service.variantValues(product, second).getFirst().values()).extracting(ValueRef::code)
                .containsExactly("PAPER");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM product.product_change_log WHERE product_id = ? AND change_type = 'VARIANT_UPDATED'
                AND 'descriptiveValues' = any(changed_fields)""", Long.class, product)).isEqualTo(3L);

        // A left-out attribute has no value; an undeclared one is refused; a foreign variant is not found.
        service.replaceVariantValues(product, first, List.of());
        assertThat(service.variantValues(product, first).getFirst().values()).isEmpty();
        assertThat(errorOf(() -> service.replaceVariantValues(product, first, List.of(value(COLOR, GREY)))))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(errorOf(() -> service.replaceVariantValues(draftProduct(), second, List.of())))
                .isEqualTo(ErrorCode.VARIANT_NOT_FOUND);

        // Dropping the declaration takes the variants' values with it.
        service.replaceDescriptives(product, List.of());
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product.variant_descriptive_values WHERE variant_id IN (?, ?)",
                Long.class, first, second)).isZero();
    }
}
