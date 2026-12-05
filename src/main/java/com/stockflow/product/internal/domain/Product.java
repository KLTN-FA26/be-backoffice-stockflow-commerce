package com.stockflow.product.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.domain.AggregateRoot;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.contracts.CatalogListingChanged;
import com.stockflow.contracts.ProductDiscontinued;
import com.stockflow.product.api.ProductKind;
import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.api.TaxClass;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * <b>Aggregate root of the product module: one product master row</b> ({@code product.products}).
 *
 * <p>SCRUM-56 (WBS 3.1.1.2) landed the master-data fields. The lifecycle is kltn-docs 01 §5.1 as decided again on
 * 2026-12-04 (vòng đời mới): {@link #publish} (DRAFT or UNPUBLISHED to PUBLISHED), {@link #unpublish} (PUBLISHED to
 * UNPUBLISHED, with a reason) and {@link #discontinue} (the terminal edge, with a reason), all following
 * {@link ProductStatus#canTransitionTo}'s table. There is no submission, approval, rejection, suspension or resumption
 * any more, and so no four-eyes on a product: the Sales Manager or the System Admin publishes a draft directly, and
 * what submitting used to check is checked when publishing (01 BR-05). {@link #updateDetails} guards on
 * {@code DRAFT} (BR-13). SCRUM-87 requires the tax class of every new or edited draft. The product is described in
 * Vietnamese only: the English name and description it once carried were dropped (owner decision 2026-11-27,
 * V20270106000200), so 01 BR-05's "English name" has nothing left to check.</p>
 *
 * <p>What is deliberately <b>not</b> on the product (the PIM model, docs 01): logistics — weight,
 * dimensions, package — belong to the inventory item of each SKU (BR-08), and the gallery
 * images belong to a variant (decision D5). The product's one image of its own, its storefront card's (ADR-0012),
 * is kept on its row by {@code ProductImageService}, outside this aggregate and its version. The product's selling SKUs are its variants, created with the
 * product: one default variant whose SKU is the product code, or, for a product created with variant
 * axes, every combination of its options, SKUs by the code rule and the first one the default.
 * What publishing or unpublishing does to the variants (01 §4.9: they follow the product off the storefront and come
 * back with it) is {@code ProductVariantService}'s, in the same transaction.</p>
 *
 * <p>No Spring, no JPA, no annotations — {@code ArchitectureTest.domainDoesNotDependOnFrameworks}
 * enforces it. {@code code} is immutable once created, as the {@code tg_products_immutable} trigger
 * states again. Transition guards throw {@link InvalidProductStatusTransitionException} (a dedicated
 * {@code BusinessException}), never {@code IllegalStateException}.</p>
 */
public final class Product extends AggregateRoot {

    /** {@code ck_products_code}, stated again. Also a valid variant SKU, which the default variant of a
     *  product without axes needs, and the stem of the rule-built SKUs of one with axes. */
    public static final Pattern CODE = Pattern.compile("[A-Z0-9][A-Z0-9_-]{0,49}");

    /** {@code product.products.discontinue_reason} / {@code unpublish_reason}: the longest reason stored. */
    public static final int MAX_REASON_LENGTH = 500;

    private final ProductId id;
    private final String code;

    private String name;
    private UUID brandId;
    private UUID categoryId;
    private String shortDescription;
    private String description;
    private TaxClass taxClass;
    private ProductKind kind;
    private ProductStatus status;
    private final long version;

    private Instant publishedAt;
    private Instant discontinuedAt;
    private String discontinueReason;
    private Instant unpublishedAt;
    private String unpublishReason;

    public Product(ProductId id, String code, String name, UUID brandId, UUID categoryId,
                   String shortDescription, String description, TaxClass taxClass,
                   ProductKind kind, ProductStatus status, long version, Instant publishedAt,
                   Instant discontinuedAt, String discontinueReason, Instant unpublishedAt, String unpublishReason) {
        this.id = Objects.requireNonNull(id, "id");
        this.code = requireCode(code);
        this.name = requireNonBlank(name, "name");
        this.brandId = brandId;
        this.categoryId = categoryId;
        this.shortDescription = shortDescription;
        this.description = description;
        this.taxClass = taxClass;
        this.kind = requireCustomizable(kind);
        this.status = Objects.requireNonNull(status, "status");
        this.version = version;
        this.publishedAt = publishedAt;
        this.discontinuedAt = discontinuedAt;
        this.discontinueReason = discontinueReason;
        this.unpublishedAt = unpublishedAt;
        this.unpublishReason = unpublishReason;
    }

    /**
     * A new product master row, always born {@link ProductStatus#DRAFT}. The tax class is required here,
     * as the request requires it; the constructor still accepts a row without one, because legacy rows are
     * loaded through it.
     */
    public static Product draft(String code, String name, UUID brandId, UUID categoryId,
                                String shortDescription, String description, TaxClass taxClass) {
        return new Product(ProductId.newId(), code, name, brandId, categoryId,
                shortDescription, description, requireTaxClass(taxClass), ProductKind.CUSTOMIZABLE,
                ProductStatus.DRAFT,
                0L, null, null, null, null, null);
    }

    /**
     * Replace every editable field. {@code code} is not a parameter: it is fixed at creation. Returns the
     * names of the fields whose value changed, for the product's history.
     *
     * <p>{@code DRAFT}-only (kltn-docs 01 BR-13, §4.6 step 1): the name, tax class, category and brand are what
     * quotes, invoices and the storefront already show once the product is published; a wrong one is corrected by a
     * new product and the old one discontinued (01 edge cases). The variants' selling content (slug, SEO) is edited
     * through the catalog and is not affected.</p>
     */
    public List<String> updateDetails(String name, UUID brandId, UUID categoryId,
                                      String shortDescription, String description, TaxClass taxClass) {
        requireStatus(ProductStatus.DRAFT, "edited");
        String newName = requireNonBlank(name, "name");
        TaxClass newTaxClass = requireTaxClass(taxClass);
        List<String> changed = new ArrayList<>();
        if (!Objects.equals(this.name, newName)) changed.add("name");
        if (!Objects.equals(this.brandId, brandId)) changed.add("brandId");
        if (!Objects.equals(this.categoryId, categoryId)) changed.add("categoryId");
        if (!Objects.equals(this.shortDescription, shortDescription)) changed.add("shortDescription");
        if (!Objects.equals(this.description, description)) changed.add("description");
        if (this.taxClass != newTaxClass) changed.add("taxClass");
        this.name = newName;
        this.brandId = brandId;
        this.categoryId = categoryId;
        this.shortDescription = shortDescription;
        this.description = description;
        this.taxClass = newTaxClass;
        return List.copyOf(changed);
    }

    /**
     * WF-05 D-8 (decided 24/11; Q-21, HĐ-7): the product's VAT group set or changed on its own, in any status. The
     * class is a fiscal fact about the goods, not part of what is sold: a published product whose class was never set
     * is invoiced at the highest rate and held back from the automatic issuing (TAX_CLASS_UNKNOWN), and the only edit
     * that sets a class ({@link #updateDetails}) is for a DRAFT - the accountant was told to assign a class nobody could.
     * So it is its own action, with its own permission and history, and it moves no workflow status. It affects what
     * is drawn up from now on (quotes, invoice drafts); a draft drawn up before is caught by the recheck before it is
     * issued. Never cleared: an unknown class is what this fixes.
     *
     * @return whether the class changed (the same class again changes nothing and writes no history)
     * @throws BusinessException {@code VALIDATION_FAILED} without a class
     */
    public boolean changeTaxClass(TaxClass taxClass) {
        if (taxClass == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A tax class is required",
                    List.of(new FieldError("taxClass", "A tax class is required", "NotNull")));
        }
        if (this.taxClass == taxClass) {
            return false;
        }
        this.taxClass = taxClass;
        return true;
    }

    /**
     * An edit quotes the version it read (SCRUM-461): a product changed since answers
     * {@code OPTIMISTIC_LOCK}. The row is locked when this is called, so the comparison cannot be
     * overtaken between the check and the write.
     */
    public void requireVersion(long expected) {
        if (expected != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Product %s changed since it was read (version %d, now %d); reload it".formatted(id, expected, version));
        }
    }

    /**
     * DRAFT or UNPUBLISHED to PUBLISHED (kltn-docs 01 §4.5 step 1, §4.9 step 2, BR-05, chốt lại 2026-12-04, vòng đời
     * mới). What submitting for approval used to require is required here, in the order the docs check it: a
     * category, then a brand (a product is identified by name, code, category and brand, 01 §3), then a tax class
     * (SCRUM-87; a draft always has one since then, but a row written another way may not). Each refusal names its
     * field. No published variant is required, and none is published by this: the variants that come back are the
     * ones the product took off with it, which {@code ProductVariantService} decides. Publishing a published product
     * changes nothing and answers false, so a retried request does not fail.
     *
     * <p><b>The category rule is stated once, here.</b> The category lives in
     * {@code product.product_categories}, which a {@code CHECK} cannot see; the only database statement
     * would be a trigger whose body names that table and {@code is_primary} as text, so a later rename
     * would pass its migration and then fail every publication at runtime. Only this aggregate writes
     * the primary category, and only while DRAFT, so the trigger would guard a path nothing takes. The brand and the
     * tax class are on the row but are not stated again as a {@code CHECK} either: a published product may have
     * neither (the demo seed's were approved before a brand was asked for, and WF-05 D-8 met published products with
     * no tax class), and {@code fk_products_brand} sets the brand to null when a brand row goes. They are asked only
     * at the moment of publishing, which is what 01 BR-05 says - the brand only of a first publication (from DRAFT):
     * it cannot be set any more once the product has left DRAFT, while the tax class has an action of its own in any
     * status ({@link #changeTaxClass}).</p>
     *
     * @return whether the product moved (false when it was already PUBLISHED)
     */
    public boolean publish(Instant now) {
        if (status == ProductStatus.PUBLISHED) {
            return false;
        }
        requireCanTransitionTo(ProductStatus.PUBLISHED);
        if (categoryId == null) {
            String message = "A category is required before publishing";
            throw new BusinessException(ErrorCode.PRODUCT_CATEGORY_REQUIRED, message,
                    List.of(new FieldError("categoryId", message, ErrorCode.PRODUCT_CATEGORY_REQUIRED.name())));
        }
        // The brand is asked of a first publication only: it can be chosen only while DRAFT (BR-13), so asking it
        // again of an UNPUBLISHED product whose brand was never set (the demo seed) or was cleared by
        // fk_products_brand would leave it unpublished for good.
        if (brandId == null && status == ProductStatus.DRAFT) {
            String message = "A brand is required before publishing";
            throw new BusinessException(ErrorCode.PRODUCT_BRAND_REQUIRED, message,
                    List.of(new FieldError("brandId", message, ErrorCode.PRODUCT_BRAND_REQUIRED.name())));
        }
        if (taxClass == null) {
            String message = "A tax class is required before publishing";
            throw new BusinessException(ErrorCode.PRODUCT_DETAILS_REQUIRED, message,
                    List.of(new FieldError("taxClass", message, ErrorCode.PRODUCT_DETAILS_REQUIRED.name())));
        }
        this.status = ProductStatus.PUBLISHED;
        this.publishedAt = Objects.requireNonNull(now, "now");
        this.unpublishedAt = null;
        this.unpublishReason = null;
        registerEvent(new ProductEvent.CatalogChanged(new CatalogListingChanged(id.value())));
        return true;
    }

    /**
     * PUBLISHED to UNPUBLISHED, with a reason (kltn-docs 01 §4.9 step 1, BR-14, chốt lại 2026-12-04, vòng đời mới):
     * off the storefront; no new design, design submission, customer's SKU, quote or order; orders already running go
     * on. It replaces both the old "unpublish" (back to APPROVED) and the suspension (INACTIVE). When and why are what
     * {@code ck_products_unpublished} requires of an UNPUBLISHED row; {@code publishedAt} stays, the last time it went
     * up. Its PUBLISHED variants follow it, in the same transaction ({@code ProductVariantService}).
     */
    public void unpublish(String reason, Instant now) {
        requireCanTransitionTo(ProductStatus.UNPUBLISHED);
        this.unpublishReason = requireReason(reason);
        this.status = ProductStatus.UNPUBLISHED;
        this.unpublishedAt = Objects.requireNonNull(now, "now");
        registerEvent(new ProductEvent.CatalogChanged(new CatalogListingChanged(id.value())));
    }

    /**
     * Terminal (WBS 3.1.8.1). Valid from {@code DRAFT}, {@code PUBLISHED} or {@code UNPUBLISHED} per
     * {@link ProductStatus#canTransitionTo} (kltn-docs 01 §4.9 step 3, chốt lại 2026-12-04, vòng đời mới).
     * {@code reason} is mandatory and is what {@code ck_products_discontinue_reason} requires of a discontinued row;
     * {@code discontinuedAt} is what {@code ck_products_discontinued} requires. An unpublished product keeps when and
     * why it was unpublished.
     *
     * <p><b>BR-PRD-005 is a warning, not a block</b>: discontinuing leaves the remaining stock and the
     * orders and production orders already running to be processed (kltn-docs 01 §4.9 step 3, BR-14).
     * Which of them still reference the product is read by the application service
     * ({@code SkuReferenceProbe}), which needs other modules; it is shown to the person, never refused.
     * What a discontinued product cannot do is take new quote or order lines, or new production orders.</p>
     */
    public void discontinue(String reason, Instant now) {
        requireCanTransitionTo(ProductStatus.DISCONTINUED);
        this.discontinueReason = requireReason(reason);
        this.status = ProductStatus.DISCONTINUED;
        this.discontinuedAt = Objects.requireNonNull(now, "now");
        registerEvent(new ProductEvent.Discontinued(new ProductDiscontinued(id.value(), now)));
    }

    /** Only a product that was never published is deleted (kltn-docs 01 BR-02, §4.9 step 4). */
    public void requireDeletable() {
        if (status != ProductStatus.DRAFT) {
            throw new BusinessException(ErrorCode.PRODUCT_NOT_DELETABLE,
                    "Product %s is %s; only a DRAFT product can be deleted".formatted(id, status));
        }
    }

    /** Whether the product's media, variants, attributes and units may be changed now: in every status but
     *  DISCONTINUED (kltn-docs 01 §4.6 step 2, chốt lại 2026-12-04, vòng đời mới). An unpublished product is still
     *  maintained. */
    public boolean acceptsChanges() {
        return status != ProductStatus.DISCONTINUED;
    }

    private void requireCanTransitionTo(ProductStatus target) {
        if (!status.canTransitionTo(target)) {
            throw new InvalidProductStatusTransitionException(id, status, target);
        }
    }

    private void requireStatus(ProductStatus required, String action) {
        if (status != required) {
            throw new InvalidProductStatusTransitionException(id,
                    "cannot be %s while %s (must be %s)".formatted(action, status, required));
        }
    }

    /** A reason people can read later: not blank, at most the column's length; stored stripped. */
    private static String requireReason(String reason) {
        String value = reason == null ? "" : reason.strip();
        if (value.isEmpty() || value.length() > MAX_REASON_LENGTH) {
            String message = "A reason of 1.." + MAX_REASON_LENGTH + " characters is required";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                    List.of(new FieldError("reason", message, value.isEmpty() ? "NotBlank" : "Size")));
        }
        return value;
    }

    private static String requireCode(String code) {
        if (code == null || !CODE.matcher(code).matches()) {
            throw new IllegalArgumentException("code must match " + CODE.pattern());
        }
        return code;
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }

    /**
     * Every product is CUSTOMIZABLE (kltn-docs 01 BR-19, team plan 5-9); {@code ck_products_kind} says it too. Null is a
     * row or a caller that never named one.
     */
    private static ProductKind requireCustomizable(ProductKind kind) {
        if (kind != null && kind != ProductKind.CUSTOMIZABLE) {
            throw new IllegalArgumentException("Every product is CUSTOMIZABLE, not " + kind);
        }
        return ProductKind.CUSTOMIZABLE;
    }

    private static TaxClass requireTaxClass(TaxClass taxClass) {
        if (taxClass == null) {
            throw new IllegalArgumentException("taxClass must not be null");
        }
        return taxClass;
    }

    public ProductId id() { return id; }
    public String code() { return code; }
    public String name() { return name; }
    public UUID brandId() { return brandId; }
    public UUID categoryId() { return categoryId; }
    public String shortDescription() { return shortDescription; }
    public String description() { return description; }
    public TaxClass taxClass() { return taxClass; }
    public ProductKind kind() { return kind; }
    public ProductStatus status() { return status; }
    public long version() { return version; }
    public Instant publishedAt() { return publishedAt; }
    public Instant discontinuedAt() { return discontinuedAt; }
    public String discontinueReason() { return discontinueReason; }
    public Instant unpublishedAt() { return unpublishedAt; }
    public String unpublishReason() { return unpublishReason; }
}
