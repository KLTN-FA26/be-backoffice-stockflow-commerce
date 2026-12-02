package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * The quote's shipping fee line (shipping fee plan 2026-12-01, VC-1, VC-2): {@code F = sum of S_i x c_i} over the
 * surcharges per carton Sales set. Pure: no Spring, no rows. The vehicle budget it was once set against was removed
 * with the quote's shipping estimate (decision 2026-12-02, Q13).
 */
public final class ShippingFeeMath {

    private ShippingFeeMath() {
    }

    /** One line's surcharge as Sales set it: {@code surchargePerCarton} null when not set yet. */
    public record Surcharge(int cartons, BigDecimal surchargePerCarton) {
    }

    /** {@code F = sum of S_i x c_i} over the lines carrying a surcharge (VC-1); whole VND, 0 for none. */
    public static BigDecimal fee(List<Surcharge> surcharges) {
        BigDecimal fee = BigDecimal.ZERO;
        for (Surcharge s : surcharges) {
            if (s.surchargePerCarton() != null) {
                fee = fee.add(s.surchargePerCarton().multiply(BigDecimal.valueOf(s.cartons())));
            }
        }
        return fee.setScale(0, RoundingMode.UNNECESSARY);
    }
}
