package com.stockflow.product.internal.controller;

import com.stockflow.common.api.PageResponse;
import com.stockflow.product.api.ProductDiscontinuation;
import com.stockflow.product.api.ProductSummary;
import com.stockflow.product.internal.controller.dto.ProductDiscontinuationResponse;
import com.stockflow.product.internal.controller.dto.ProductResponse;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Builds {@link ProductResponse}s. It used to look up who submitted and who approved a product and whether the caller
 * might approve it; the approval went with the new lifecycle (kltn-docs 01 §5, chốt lại 2026-12-04), so what is left
 * is the mapping, kept in one place for the controllers that answer with a product.
 */
@Component
class ProductResponses {

    private final ProductWebMapper mapper;

    ProductResponses(ProductWebMapper mapper) {
        this.mapper = mapper;
    }

    ProductResponse toResponse(ProductSummary product) {
        return mapper.toResponse(product);
    }

    ProductResponse toDetail(ProductSummary product, List<ProductSummary> possibleDuplicates) {
        return mapper.toDetail(product, possibleDuplicates);
    }

    PageResponse<ProductResponse> toResponses(PageResponse<ProductSummary> page) {
        return page.map(mapper::toResponse);
    }

    ProductDiscontinuationResponse toResponse(ProductDiscontinuation discontinuation) {
        return mapper.toResponse(discontinuation, toResponse(discontinuation.product()));
    }
}
