package com.stockflow.order.internal.controller.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The customer history card (B3.2; THIET-KE k.5; BR-Q27), one type per audience so an answer cannot carry what its
 * reader may not see: {@link Summary} is Sales' and has no cost or margin field at all; {@link Margins} is the Sales
 * Manager's and the Accountant's ({@code sales-customer-history-margins:READ}).
 */
public final class CustomerHistoryResponses {

    private CustomerHistoryResponses() {
    }

    /**
     * {@code GET /orders/customer-history/{customerId}}.
     *
     * @param completedOrders orders sold: contract signed, neither it nor the order cancelled
     * @param revenue12m      their net amount (before VAT) for contracts signed in the last 12 months, VND
     */
    public record Summary(UUID customerId, long completedOrders, BigDecimal revenue12m, Instant firstOrderAt,
                          Instant latestOrderAt, BigDecimal overdueAmount, boolean hasOverdue, long failedDeliveries,
                          long returns, List<LastSoldSku> skus) {
    }

    /** The price of one piece the SKU was last sold at; the three facts null when it never was. */
    public record LastSoldSku(String sku, BigDecimal lastSoldUnitPrice, LocalDate lastSoldOn, String lastOrderNumber) {
    }

    /** {@code GET /orders/customer-history/{customerId}/margins}. */
    public record Margins(UUID customerId, List<SkuSales> skus) {
    }

    public record SkuSales(String sku, List<Sale> sales) {
    }

    /**
     * @param costAtTheTime the unit cost the sale's price break was sent with; null for a quote sent before it was kept
     * @param marginOnPrice (price - cost) / price in percent, two decimals; null without a cost
     */
    public record Sale(String orderNumber, LocalDate soldOn, BigDecimal unitPrice, BigDecimal costAtTheTime,
                       BigDecimal marginOnPrice) {
    }
}
