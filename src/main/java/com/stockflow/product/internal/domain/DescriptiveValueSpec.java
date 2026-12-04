package com.stockflow.product.internal.domain;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * What a caller asks one descriptive attribute of a variant to hold. Exactly the field that matches the attribute's
 * type may be set; {@link ProductAttributeSet#variantValues} refuses the rest.
 */
public record DescriptiveValueSpec(UUID attributeId, List<UUID> valueIds, String text, BigDecimal number,
                                   Boolean bool) {

    public DescriptiveValueSpec {
        valueIds = valueIds == null ? List.of() : List.copyOf(valueIds);
    }
}
