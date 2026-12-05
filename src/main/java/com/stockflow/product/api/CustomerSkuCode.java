package com.stockflow.product.api;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.util.Locale;

/**
 * The code a Production Coordinator types for a customer's own SKU when approving a design (kltn-docs 12 §4.5, chốt lại
 * 2026-12-05: the code is entered, no longer generated). It is any SKU the system holds ({@link Sku}: capitals, digits,
 * {@code - _ .}, at most 64 characters, stripped and upper-cased) that starts with the source variant's SKU and a
 * hyphen and has at least one character after it - {@code LY95-650-TRANG-TRASEN01} for the variant
 * {@code LY95-650-TRANG}. Whether the code is still free is the issuer's question ({@link CustomerSkus#checkSku}).
 */
public final class CustomerSkuCode {

    private CustomerSkuCode() {
    }

    /**
     * {@code requested} as stored, or a {@code CUSTOMER_SKU_INVALID} refusal saying what is wrong with it.
     *
     * @param sourceSku the SKU of the variant the design was drawn on
     */
    public static String normalize(String sourceSku, String requested) {
        if (requested == null || requested.isBlank()) {
            throw new BusinessException(ErrorCode.CUSTOMER_SKU_INVALID, "A customer SKU is required to approve")
                    .localized("refusal.customerSku.required");
        }
        String prefix = sourceSku.strip().toUpperCase(Locale.ROOT) + "-";
        String code;
        try {
            code = new Sku(requested).code();
        } catch (IllegalArgumentException malformed) {
            throw new BusinessException(ErrorCode.CUSTOMER_SKU_INVALID,
                    "A SKU is capitals, digits, '-', '_' and '.', starts with a letter or digit and has at most "
                            + Sku.MAX_LENGTH + " characters").localized("refusal.customerSku.malformed", Sku.MAX_LENGTH);
        }
        if (!code.startsWith(prefix) || code.length() == prefix.length()) {
            throw new BusinessException(ErrorCode.CUSTOMER_SKU_INVALID,
                    "A customer SKU starts with " + prefix + " and has something after it")
                    .localized("refusal.customerSku.prefix", prefix);
        }
        return code;
    }
}
