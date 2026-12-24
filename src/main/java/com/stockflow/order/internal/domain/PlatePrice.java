package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The price of ONE plate of a print method (owner decision 23/12/2026): for every print product type
 * ({@code printProductTypeId} null, the general price) or for one, which wins over the general one. The Sales Manager
 * keeps it; a plate set costs it times its plates, so nobody types a set's cost any more.
 *
 * <p>Whole dong above 0 and at most {@link #MAX}, stated again by {@code ck_plate_price_unit_price}. The column would
 * round a fraction silently, so a price that is not whole is refused here.</p>
 */
public record PlatePrice(UUID id, String methodCode, UUID printProductTypeId, BigDecimal unitPrice) {

    /**
     * Far above any plate, so {@link PlateSet#MAX_PLATES} of them still fit {@code plate_set.cost} and a price typed
     * with a few zeros too many is refused.
     */
    public static final BigDecimal MAX = new BigDecimal("1000000000000");

    public PlatePrice {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(methodCode, "methodCode");
        unitPrice = requireUnitPrice(unitPrice);
    }

    /**
     * {@code plates} at {@code unitPrice}; null when there is no price or no plate, which is "no cost", never 0.
     */
    public static BigDecimal amount(BigDecimal unitPrice, int plates) {
        return unitPrice == null || plates <= 0 ? null : unitPrice.multiply(BigDecimal.valueOf(plates));
    }

    /** @throws BusinessException {@code PLATE_PRICE_INVALID} (field {@code unitPrice}) unless whole, above 0, in range */
    public static BigDecimal requireUnitPrice(BigDecimal price) {
        if (price == null) {
            throw invalid("unitPrice", "NotNull", "The price of one plate is required");
        }
        if (price.signum() <= 0) {
            throw invalid("unitPrice", "Positive", "The price of one plate is above 0");
        }
        if (price.compareTo(MAX) > 0) {
            throw invalid("unitPrice", "Max", "The price of one plate is too large");
        }
        try {
            return price.setScale(0, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException notWhole) {
            throw invalid("unitPrice", "Whole", "The price of one plate is whole dong");
        }
    }

    public static BusinessException invalid(String field, String code, String reason) {
        return new BusinessException(ErrorCode.PLATE_PRICE_INVALID, reason,
                List.of(new FieldError(field, reason, code)));
    }
}
