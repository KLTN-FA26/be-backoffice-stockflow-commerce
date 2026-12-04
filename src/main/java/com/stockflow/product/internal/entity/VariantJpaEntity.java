package com.stockflow.product.internal.entity;

import com.stockflow.common.persistence.BaseEntity;
import com.stockflow.product.internal.domain.VariantStatus;
import com.stockflow.product.internal.domain.VariantUnpublishedCause;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * JPA mapping of a variant (table {@code product.variants}): one sellable form of a product,
 * identified everywhere downstream by its {@code sku}.
 *
 * <p>A variant is the catalogue's alone since V20270105000100: a customer's own SKU is a row of
 * {@code product.customer_skus} drawn on one ({@code CustomerSkuJpaEntity}), and no variant has an inventory item -
 * it carries the carton ({@code inventory.uom_conversions.variant_id}) and the standard price that its customers' SKUs
 * are packed in and priced from. The SKU may be renamed only while the variant is {@code DRAFT}, that is until its
 * first publication, since a variant never goes back to DRAFT (kltn-docs 01 BR-01, chốt lại 2026-12-04;
 * {@code tg_variants_sku_frozen}), and never to a customer's SKU's code ({@code tg_variants_code_free}).
 * {@code attributeSignature} is the normalised attribute combination ({@code COLOR=GREY;SIZE=12OZ}) that
 * {@code uk_variants_combination} keeps unique per product.</p>
 */
@Entity
@Table(name = "variants", schema = "product")
public class VariantJpaEntity extends BaseEntity {

    @Column(name = "product_id", nullable = false, updatable = false)
    private UUID productId;

    @Column(name = "sku", nullable = false, length = 64)
    private String sku;

    @Column(name = "name", nullable = false, length = 255)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private VariantStatus status;

    /** Why it is UNPUBLISHED, set exactly then ({@code ck_variants_unpublished_cause}; kltn-docs 01 §5.2). */
    @Enumerated(EnumType.STRING)
    @Column(name = "unpublished_cause", length = 16)
    private VariantUnpublishedCause unpublishedCause;

    @Column(name = "is_default", nullable = false)
    private boolean defaultVariant;

    @Column(name = "attribute_signature", nullable = false, length = 512)
    private String attributeSignature;

    @Column(name = "position", nullable = false)
    private int position;

    @Column(name = "obsoleted_at")
    private Instant obsoletedAt;

    /**
     * Whether a carton of this variant may be turned (owner decision Q9, V20270104000200): every SKU of the variant is
     * packed in its carton, so inventory and the load planner ask the variant, through {@code inventory :: spi}.
     */
    @Column(name = "rotatable", nullable = false)
    private boolean rotatable = true;

    /** The variant's own description: HTML cleaned by {@code RichTextPolicy}; null shows the product's (ADR-0013). */
    @Column(name = "description", columnDefinition = "text")
    private String description;

    /** Storefront slug of the variant (kltn-docs 13 BR-09, Q15): born from the SKU, frozen once first published. */
    @Column(name = "slug", nullable = false, length = 255)
    private String slug;

    @Column(name = "seo_title", length = 255)
    private String seoTitle;

    @Column(name = "seo_description", columnDefinition = "text")
    private String seoDescription;

    /**
     * When and by whom it was last published: set exactly while PUBLISHED ({@code ck_variants_published}). The
     * storefront "mark" of 2026-12-02 (13 BR-19) is the status since 2026-12-04 (kltn-docs 01 §5.2, vòng đời mới).
     */
    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "published_by", length = 100)
    private String publishedBy;

    /** Stamped by {@code tg_variants_preserve_slug} on the first publication and never moved: read only here. */
    @Column(name = "first_published_at", insertable = false, updatable = false)
    private Instant firstPublishedAt;

    protected VariantJpaEntity() {
    }

    public VariantJpaEntity(UUID id, UUID productId, String sku, String name, String attributeSignature,
                            int position, boolean defaultVariant) {
        super(id);
        this.productId = productId;
        this.sku = sku;
        this.name = name;
        this.attributeSignature = attributeSignature;
        this.position = position;
        this.defaultVariant = defaultVariant;
        this.status = VariantStatus.DRAFT;
        this.slug = defaultSlug(sku);
    }

    /**
     * The slug a SKU gives, as a product's code gives its slug ({@code Slugs.of}): lower case, every run of other
     * characters one hyphen, no hyphen at either end. {@code ck_variants_sku} makes it non-empty.
     */
    public static String defaultSlug(String sku) {
        return sku.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
    }

    public void setDetails(String sku, String name, String attributeSignature, int position) {
        // A slug still the one the old SKU gave, never on the storefront, follows a renamed SKU.
        if (firstPublishedAt == null && this.sku != null && slug.equals(defaultSlug(this.sku))) {
            this.slug = defaultSlug(sku);
        }
        this.sku = sku;
        this.name = name;
        this.attributeSignature = attributeSignature;
        this.position = position;
    }

    public void describe(String description) {
        this.description = description;
    }

    public void setRotatable(boolean rotatable) {
        this.rotatable = rotatable;
    }

    /** Terminal; a final variant is never on the storefront ({@code ck_variants_published}). */
    public void obsolete(Instant now) {
        this.status = VariantStatus.OBSOLETE;
        this.obsoletedAt = now;
        this.unpublishedCause = null;
        this.publishedAt = null;
        this.publishedBy = null;
    }

    /** Takes the slug the caller checked to be free (a SKU folding onto another's slug gets a suffix). */
    public void useSlug(String slug) {
        this.slug = slug;
    }

    /** Storefront content of the variant (kltn-docs 13 BR-18); the slug only until it has been on the storefront. */
    public void editCommerce(String slug, String seoTitle, String seoDescription) {
        this.slug = slug;
        this.seoTitle = seoTitle;
        this.seoDescription = seoDescription;
    }

    /** On the storefront (kltn-docs 01 §4.5 step 2); the checklist and the transition table are the caller's. */
    public void publish(String by, Instant now) {
        this.status = VariantStatus.PUBLISHED;
        this.unpublishedCause = null;
        this.publishedAt = now;
        this.publishedBy = by;
    }

    /** Off the storefront, saying why (01 §5.2); the transition table is the caller's. */
    public void unpublish(VariantUnpublishedCause cause) {
        this.status = VariantStatus.UNPUBLISHED;
        this.unpublishedCause = java.util.Objects.requireNonNull(cause, "cause");
        this.publishedAt = null;
        this.publishedBy = null;
    }

    public UUID getProductId() { return productId; }
    public String getSku() { return sku; }
    public String getName() { return name; }
    public VariantStatus getStatus() { return status; }
    public boolean isDefaultVariant() { return defaultVariant; }
    public String getAttributeSignature() { return attributeSignature; }
    public int getPosition() { return position; }
    public Instant getObsoletedAt() { return obsoletedAt; }
    public boolean isRotatable() { return rotatable; }
    public String getDescription() { return description; }
    public String getSlug() { return slug; }
    public String getSeoTitle() { return seoTitle; }
    public String getSeoDescription() { return seoDescription; }
    public Instant getPublishedAt() { return publishedAt; }
    public String getPublishedBy() { return publishedBy; }
    public Instant getFirstPublishedAt() { return firstPublishedAt; }
    public VariantUnpublishedCause getUnpublishedCause() { return unpublishedCause; }
    public boolean isPublished() { return status == VariantStatus.PUBLISHED; }
}
