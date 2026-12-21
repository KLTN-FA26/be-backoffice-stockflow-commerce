package com.stockflow.product.spi;

import java.math.BigDecimal;
import java.util.Map;

/**
 * The VAT rate in force today for each product tax class, shown as a general listing; a quote line copies the rate
 * of the quote's delivery day instead (kltn-docs 14 BR-21, owner 21/12/2026), worked out when the quote is saved.
 * Implemented by {@code order}, which keeps the rates and their temporary periods ({@code ordering.tax_rate},
 * {@code ordering.tax_rate_period}); here so the customer SKU list the quote editor reads can carry each SKU's rate
 * (R5-4) without the product module depending on order, which depends on it.
 */
public interface TaxRatesToday {

    /** Each class's rate on today's business day, a percentage, by class name ({@code STANDARD}, ...). */
    Map<String, BigDecimal> today();
}
