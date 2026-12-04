package com.stockflow.catalog.internal.service;

import com.stockflow.catalog.api.CatalogMatch;
import com.stockflow.catalog.api.CatalogSearch;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * {@link CatalogSearch} over the storefront's variant search ({@link CatalogVariantService}): one search, ranked by
 * relevance, first page only. A match is one variant on the storefront, as a card of the storefront is (kltn-docs 13
 * chốt lại 2026-12-02).
 */
@Service
@Transactional(readOnly = true)
class CatalogSearchQueries implements CatalogSearch {

    private final CatalogVariantService variants;

    CatalogSearchQueries(CatalogVariantService variants) {
        this.variants = variants;
    }

    @Override
    public List<CatalogMatch> search(String text, int limit) {
        if (text == null || text.isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "text is required");
        }
        if (limit < 1 || limit > MAX_RESULTS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "limit must be between 1 and " + MAX_RESULTS);
        }
        return variants.search(text.strip(), "relevance", null, 0, limit).items().stream()
                .map(card -> new CatalogMatch(card.title(), card.slug(),
                        List.of(new CatalogMatch.Variant(card.sku(), card.title()))))
                .toList();
    }
}
