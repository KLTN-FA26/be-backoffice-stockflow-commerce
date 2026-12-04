package com.stockflow.product.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.api.TaxClass;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The product's own lifecycle (kltn-docs 01 §5, chốt lại 2026-12-04, vòng đời mới): DRAFT → PUBLISHED ⇄ UNPUBLISHED,
 * any of them → DISCONTINUED. No approval: publishing checks the category, the brand and the tax class (BR-05).
 * Same style as {@code StockPackageTest}: no Spring, no database, the aggregate's own guarantees only.
 */
class ProductTest {

    private static final UUID CATEGORY = UUID.randomUUID();
    private static final UUID BRAND = UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");

    private static Product draft() {
        return Product.draft("CUP-12OZ", "Ly giấy 12oz", BRAND, CATEGORY, null, null, TaxClass.STANDARD);
    }

    /** A row as stored, in any status, with what its CHECKs require of that status. */
    private static Product storedAs(ProductStatus status, UUID brand, UUID category, TaxClass taxClass) {
        boolean wasPublished = status != ProductStatus.DRAFT;
        return new Product(ProductId.newId(), "CUP-12OZ", "Ly giấy 12oz", brand, category, null, null, taxClass,
                ProductKind.CUSTOMIZABLE, status, 3L, wasPublished ? NOW.minusSeconds(3600) : null,
                status == ProductStatus.DISCONTINUED ? NOW : null,
                status == ProductStatus.DISCONTINUED ? "end of line" : null,
                status == ProductStatus.UNPUBLISHED ? NOW.minusSeconds(60) : null,
                status == ProductStatus.UNPUBLISHED ? "recall" : null);
    }

    private static Product storedAs(ProductStatus status) {
        return storedAs(status, BRAND, CATEGORY, TaxClass.STANDARD);
    }

    private static void assertRefused(Runnable call, ErrorCode code, String field) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.errorCode()).isEqualTo(code);
            if (field != null) {
                assertThat(e.fieldErrors()).singleElement().satisfies(f -> assertThat(f.field()).isEqualTo(field));
            }
        });
    }

    @Nested
    @DisplayName("publish (01 §4.5 step 1, BR-05)")
    class Publish {

        @ParameterizedTest(name = "from {0}")
        @EnumSource(value = ProductStatus.class, names = {"DRAFT", "UNPUBLISHED"})
        @DisplayName("moves DRAFT or UNPUBLISHED to PUBLISHED, clears when and why it was unpublished, and tells the"
                + " catalog")
        void publishes(ProductStatus from) {
            Product product = storedAs(from);

            assertThat(product.publish(NOW)).isTrue();

            assertThat(product.status()).isEqualTo(ProductStatus.PUBLISHED);
            assertThat(product.publishedAt()).isEqualTo(NOW);
            assertThat(product.unpublishedAt()).isNull();
            assertThat(product.unpublishReason()).isNull();
            assertThat(product.pullDomainEvents()).singleElement().isInstanceOf(ProductEvent.CatalogChanged.class);
        }

        @Test
        @DisplayName("publishing a published product changes nothing and tells nobody")
        void publishedAgainIsANoOp() {
            Product product = storedAs(ProductStatus.PUBLISHED);
            Instant before = product.publishedAt();

            assertThat(product.publish(NOW)).isFalse();

            assertThat(product.publishedAt()).isEqualTo(before);
            assertThat(product.pullDomainEvents()).isEmpty();
        }

        @Test
        @DisplayName("refused from DISCONTINUED (terminal)")
        void refusedWhenDiscontinued() {
            Product product = storedAs(ProductStatus.DISCONTINUED);

            assertThatThrownBy(() -> product.publish(NOW)).isInstanceOf(InvalidProductStatusTransitionException.class);
            assertThat(product.status()).isEqualTo(ProductStatus.DISCONTINUED);
        }

        @Test
        @DisplayName("needs a category, then a brand, then a tax class, each refused on its own field")
        void needsCategoryBrandAndTaxClass() {
            assertRefused(() -> storedAs(ProductStatus.DRAFT, null, null, null).publish(NOW),
                    ErrorCode.PRODUCT_CATEGORY_REQUIRED, "categoryId");
            assertRefused(() -> storedAs(ProductStatus.DRAFT, null, CATEGORY, null).publish(NOW),
                    ErrorCode.PRODUCT_BRAND_REQUIRED, "brandId");
            Product withoutClass = storedAs(ProductStatus.UNPUBLISHED, BRAND, CATEGORY, null);
            assertRefused(() -> withoutClass.publish(NOW), ErrorCode.PRODUCT_DETAILS_REQUIRED, "taxClass");
            assertThat(withoutClass.status()).as("nothing moved").isEqualTo(ProductStatus.UNPUBLISHED);
            assertThat(withoutClass.unpublishReason()).isEqualTo("recall");
        }

        @Test
        @DisplayName("an UNPUBLISHED product with no brand is published again: the brand can no longer be chosen")
        void republishedWithoutBrand() {
            Product product = storedAs(ProductStatus.UNPUBLISHED, null, CATEGORY, TaxClass.STANDARD);

            assertThat(product.publish(NOW)).isTrue();

            assertThat(product.status()).isEqualTo(ProductStatus.PUBLISHED);
        }

        @Test
        @DisplayName("a DRAFT may be saved without a brand, and publishes once one is chosen")
        void brandChosenLater() {
            Product product = Product.draft("CUP-12OZ", "Ly", null, CATEGORY, null, null, TaxClass.STANDARD);
            assertRefused(() -> product.publish(NOW), ErrorCode.PRODUCT_BRAND_REQUIRED, "brandId");

            product.updateDetails("Ly", BRAND, CATEGORY, null, null, TaxClass.STANDARD);

            assertThat(product.publish(NOW)).isTrue();
        }
    }

    @Nested
    @DisplayName("unpublish (01 §4.9 step 1, BR-14)")
    class Unpublish {

        @Test
        @DisplayName("moves PUBLISHED to UNPUBLISHED with when and why, keeps when it was last published")
        void unpublishes() {
            Product product = storedAs(ProductStatus.PUBLISHED);
            Instant published = product.publishedAt();

            product.unpublish("  Tạm ngừng bán  ", NOW);

            assertThat(product.status()).isEqualTo(ProductStatus.UNPUBLISHED);
            assertThat(product.unpublishedAt()).isEqualTo(NOW);
            assertThat(product.unpublishReason()).isEqualTo("Tạm ngừng bán");
            assertThat(product.publishedAt()).isEqualTo(published);
            assertThat(product.pullDomainEvents()).singleElement().isInstanceOf(ProductEvent.CatalogChanged.class);
        }

        @Test
        @DisplayName("a reason is required: null, blank and over 500 characters are refused on the reason field")
        void needsAReason() {
            for (String bad : new String[]{null, "", "   ", "x".repeat(501)}) {
                Product product = storedAs(ProductStatus.PUBLISHED);

                assertRefused(() -> product.unpublish(bad, NOW), ErrorCode.VALIDATION_FAILED, "reason");
                assertThat(product.status()).isEqualTo(ProductStatus.PUBLISHED);
                assertThat(product.pullDomainEvents()).isEmpty();
            }
            assertThatCode(() -> storedAs(ProductStatus.PUBLISHED).unpublish("x".repeat(500), NOW))
                    .doesNotThrowAnyException();
        }

        @ParameterizedTest(name = "from {0}")
        @EnumSource(value = ProductStatus.class, names = {"DRAFT", "UNPUBLISHED", "DISCONTINUED"})
        @DisplayName("refused unless PUBLISHED")
        void onlyFromPublished(ProductStatus from) {
            Product product = storedAs(from);

            assertThatThrownBy(() -> product.unpublish("recall", NOW))
                    .isInstanceOf(InvalidProductStatusTransitionException.class);
            assertThat(product.status()).isEqualTo(from);
        }
    }

    @Nested
    @DisplayName("updateDetails")
    class UpdateDetails {

        @Test
        @DisplayName("allowed while DRAFT")
        void updateWhileDraftSucceeds() {
            Product product = draft();

            product.updateDetails("Ly mới", null, CATEGORY, null, null, TaxClass.REDUCED);

            assertThat(product.name()).isEqualTo("Ly mới");
            assertThat(product.kind()).isEqualTo(ProductKind.CUSTOMIZABLE);
            assertThat(product.taxClass()).isEqualTo(TaxClass.REDUCED);
        }

        @Test
        @DisplayName("names the fields that changed, none when nothing did")
        void updateReportsChangedFields() {
            Product product = draft();

            assertThat(product.updateDetails("Ly mới", BRAND, CATEGORY, "mô tả", null, TaxClass.REDUCED))
                    .containsExactly("name", "shortDescription", "taxClass");
            assertThat(product.updateDetails("Ly mới", BRAND, CATEGORY, "mô tả", null, TaxClass.REDUCED)).isEmpty();
            assertThat(product.updateDetails("Ly mới", null, null, "mô tả", null, TaxClass.REDUCED))
                    .containsExactly("brandId", "categoryId");
        }

        @ParameterizedTest(name = "while {0}")
        @EnumSource(value = ProductStatus.class, names = {"PUBLISHED", "UNPUBLISHED", "DISCONTINUED"})
        @DisplayName("refused once it has been published (BR-13)")
        void refusedOncePublished(ProductStatus status) {
            Product product = storedAs(status);

            assertThatThrownBy(() -> product.updateDetails("x", null, CATEGORY, null, null, TaxClass.STANDARD))
                    .isInstanceOf(InvalidProductStatusTransitionException.class);
        }

        @Test
        @DisplayName("a tax class is required, as the request DTO requires it (SCRUM-87)")
        void requiresDetails() {
            Product product = draft();

            assertThatThrownBy(() -> product.updateDetails("Ly", BRAND, CATEGORY, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("taxClass");
            assertThat(product.taxClass()).isEqualTo(TaxClass.STANDARD);
        }
    }

    @Nested
    @DisplayName("code")
    class Code {

        @Test
        @DisplayName("must fit ck_products_code: upper case, at most 50 characters")
        void codeRules() {
            assertThatThrownBy(() -> Product.draft("cup-12oz", "Ly", null, null, null, null, TaxClass.STANDARD))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> Product.draft("C".repeat(51), "Ly", null, null, null, null, TaxClass.STANDARD))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(Product.draft("CUP_12-OZ", "Ly", null, null, null, null, TaxClass.STANDARD).kind())
                    .isEqualTo(ProductKind.CUSTOMIZABLE);
        }

        @Test
        @DisplayName("a new draft needs a tax class (SCRUM-87)")
        void draftRequiresDetails() {
            assertThatThrownBy(() -> Product.draft("CUP-12OZ", "Ly", null, null, null, null, null))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("taxClass");
        }
    }

    @Nested
    @DisplayName("discontinue (01 §4.9 step 3)")
    class Discontinue {

        @Test
        @DisplayName("moves PUBLISHED to DISCONTINUED, keeps the reason and registers the event with it")
        void discontinueFromPublished() {
            Product product = storedAs(ProductStatus.PUBLISHED);

            product.discontinue("  Hết dòng sản phẩm  ", NOW);

            assertThat(product.status()).isEqualTo(ProductStatus.DISCONTINUED);
            assertThat(product.discontinuedAt()).isEqualTo(NOW);
            assertThat(product.discontinueReason()).isEqualTo("Hết dòng sản phẩm");
            List<?> events = product.pullDomainEvents();
            assertThat(events).singleElement().isInstanceOf(ProductEvent.Discontinued.class);
            ProductEvent.Discontinued discontinued = (ProductEvent.Discontinued) events.getFirst();
            assertThat(discontinued.payload().productId()).isEqualTo(product.id().value());
            assertThat(discontinued.payload().discontinuedAt()).isEqualTo(NOW);
        }

        @ParameterizedTest(name = "from {0}")
        @EnumSource(value = ProductStatus.class, names = {"DRAFT", "PUBLISHED", "UNPUBLISHED"})
        @DisplayName("allowed from every status but DISCONTINUED")
        void discontinueFromEveryLiveStatus(ProductStatus from) {
            Product product = storedAs(from);

            product.discontinue("end of line", NOW);

            assertThat(product.status()).isEqualTo(ProductStatus.DISCONTINUED);
        }

        @Test
        @DisplayName("a reason is required: null, blank and over 500 characters are refused on the reason field")
        void discontinueNeedsAReason() {
            for (String bad : new String[]{null, "", "   ", "x".repeat(501)}) {
                Product product = storedAs(ProductStatus.PUBLISHED);

                assertRefused(() -> product.discontinue(bad, NOW), ErrorCode.VALIDATION_FAILED, "reason");
                assertThat(product.status()).isEqualTo(ProductStatus.PUBLISHED);
                assertThat(product.discontinueReason()).isNull();
                assertThat(product.pullDomainEvents()).isEmpty();
            }
            assertThatCode(() -> storedAs(ProductStatus.PUBLISHED).discontinue("x".repeat(500), NOW))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("DISCONTINUED is terminal: nothing moves it, nothing changes it")
        void discontinuedIsTerminal() {
            Product product = storedAs(ProductStatus.PUBLISHED);
            product.discontinue("end of line", NOW);

            assertThatThrownBy(() -> product.discontinue("again", NOW))
                    .isInstanceOf(InvalidProductStatusTransitionException.class);
            assertThatThrownBy(() -> product.publish(NOW)).isInstanceOf(InvalidProductStatusTransitionException.class);
            assertThatThrownBy(() -> product.unpublish("x", NOW))
                    .isInstanceOf(InvalidProductStatusTransitionException.class);
            assertThat(product.acceptsChanges()).isFalse();
        }

        @Test
        @DisplayName("an unpublished product can be discontinued, and keeps when and why it was unpublished")
        void discontinueFromUnpublished() {
            Product product = storedAs(ProductStatus.UNPUBLISHED);

            product.discontinue("supplier gone", NOW);

            assertThat(product.status()).isEqualTo(ProductStatus.DISCONTINUED);
            assertThat(product.unpublishReason()).isEqualTo("recall");
            assertThat(product.unpublishedAt()).isEqualTo(NOW.minusSeconds(60));
        }
    }

    @Test
    @DisplayName("media, variants and attributes change in every status but DISCONTINUED (01 §4.6 step 2)")
    void acceptsChanges() {
        for (ProductStatus status : ProductStatus.values()) {
            assertThat(storedAs(status).acceptsChanges()).as(status.name())
                    .isEqualTo(status != ProductStatus.DISCONTINUED);
        }
    }

    @Test
    @DisplayName("only a DRAFT is deleted (01 BR-02)")
    void onlyADraftIsDeleted() {
        assertThatCode(() -> draft().requireDeletable()).doesNotThrowAnyException();
        for (ProductStatus status : List.of(ProductStatus.PUBLISHED, ProductStatus.UNPUBLISHED,
                ProductStatus.DISCONTINUED)) {
            assertRefused(() -> storedAs(status).requireDeletable(), ErrorCode.PRODUCT_NOT_DELETABLE, null);
        }
    }
}
