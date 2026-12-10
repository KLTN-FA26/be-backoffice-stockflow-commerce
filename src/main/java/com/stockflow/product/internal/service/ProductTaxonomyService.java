package com.stockflow.product.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.persistence.Specs;
import com.stockflow.product.internal.entity.BrandJpaEntity;
import com.stockflow.product.internal.repository.BrandJpaRepository;
import com.stockflow.product.internal.repository.Slugs;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Brands: the reference data a product points at (WBS 3.1.1).
 *
 * <p>A plain reference row with no lifecycle beyond {@code active}, so it is kept as an entity without an
 * aggregate. A code is fixed at creation and its slug derived from it. Deactivating is how a brand is retired: a
 * product keeps pointing at it, no product newly chooses it ({@code BRAND_INACTIVE}, SCRUM-87).</p>
 *
 * <p>The category tree that used to sit here is gone (kltn-docs open-questions A12, 2026-12-10): a product already
 * groups its variants, so a layer above it filed nothing.</p>
 */
@Service
@Transactional
public class ProductTaxonomyService {

    /** {@code ck_brands_code}. */
    private static final Pattern CODE = Pattern.compile("[A-Z0-9][A-Z0-9_-]{0,49}");
    private static final SortWhitelist BRAND_SORT = SortWhitelist.of("name", "code", "createdAt")
            .withDefaultUpdated();

    private final BrandJpaRepository brands;

    public ProductTaxonomyService(BrandJpaRepository brands) {
        this.brands = brands;
    }

    public record BrandView(UUID id, String code, String name, String slug, String logoUrl, boolean active,
                            long version) {
    }

    // ------------------------------------------------------------------ brands

    @Transactional(readOnly = true)
    public PageResponse<BrandView> brands(String search, Boolean active, int page, int size, String sort) {
        Specification<BrandJpaEntity> spec = Specification
                .<BrandJpaEntity>where(Specs.<BrandJpaEntity>contains("name", search).or(Specs.contains("code", search)))
                .and(Specs.eq("active", active));
        return Pages.toResponse(brands.findAll(spec, Pages.of(page, size, BRAND_SORT.parse(sort)))
                .map(ProductTaxonomyService::view));
    }

    @Transactional(readOnly = true)
    public BrandView brand(UUID id) {
        return view(requireBrand(id));
    }

    @Auditable(action = AuditAction.CREATE, resourceType = "product-brand", resourceId = "#result?.id()")
    public BrandView createBrand(String code, String name, String logoUrl) {
        String normalised = code(code);
        String slug = Slugs.of(normalised);
        if (brands.existsByCode(normalised) || brands.existsBySlug(slug)) {
            throw new BusinessException(ErrorCode.BRAND_CODE_ALREADY_EXISTS, "Brand " + normalised + " exists");
        }
        var brand = new BrandJpaEntity(Identifiers.newId(), normalised, slug);
        brand.setDetails(required(name, "name"), logoUrl, true);
        return view(save(brand));
    }

    @Auditable(action = AuditAction.UPDATE, resourceType = "product-brand", resourceId = "#id")
    public BrandView updateBrand(UUID id, String name, String logoUrl, boolean active) {
        var brand = requireBrand(id);
        brand.setDetails(required(name, "name"), logoUrl, active);
        return view(brands.saveAndFlush(brand));
    }

    private BrandJpaEntity requireBrand(UUID id) {
        return brands.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.BRAND_NOT_FOUND, "No brand " + id));
    }

    /** The unique constraints are the real guard against two creations racing past the check. */
    private BrandJpaEntity save(BrandJpaEntity brand) {
        try {
            return brands.saveAndFlush(brand);
        } catch (DataIntegrityViolationException e) {
            throw new BusinessException(ErrorCode.BRAND_CODE_ALREADY_EXISTS, "Brand " + brand.getCode() + " exists");
        }
    }

    private static String code(String code) {
        String value = code == null ? "" : code.strip().toUpperCase(Locale.ROOT);
        if (!CODE.matcher(value).matches()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "code must be 1-50 letters, digits, '_' or '-', starting with a letter or digit");
        }
        return value;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 255) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, field + " must be 1-255 characters");
        }
        return value.strip();
    }

    private static BrandView view(BrandJpaEntity b) {
        return new BrandView(b.getId(), b.getCode(), b.getName(), b.getSlug(), b.getLogoUrl(), b.isActive(),
                b.getVersion());
    }

}
