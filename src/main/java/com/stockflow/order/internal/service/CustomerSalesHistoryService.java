package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.CustomerSalesHistory;
import com.stockflow.order.internal.repository.CustomerSalesHistoryQueries;
import com.stockflow.payment.api.CreditPosition;
import com.stockflow.payment.api.PaymentService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The customer history card (B3.2; KE-HOACH 3.9, BR-Q27; THIET-KE k.5): worked out when it is opened, never stored.
 *
 * <p><b>Two audiences, two answers.</b> {@link #summary} is what Sales may read - orders, revenue, dates, what is
 * overdue, failed deliveries, returns and the price each SKU was last sold at - and carries no cost and no margin: its
 * type has no such field at all. {@link #margins} is the Sales Manager's and the Accountant's
 * ({@code sales-customer-history-margins:READ}, owner's table LUONG-NGHIEP-VU §6 and decision 16/12/2026; not
 * {@code sales-cost-sheets:READ}: a unit cost is not a deal's margin, and the coordinator has no customer history): each sale's price beside the cost its break was sent with.</p>
 *
 * <p><b>Scope.</b> Back office only. Whoever reads the margins card reads every customer; anyone else only a customer
 * they act for (14 BR-25), as the quote request progress does - 409 {@code CUSTOMER_OWNED_BY_OTHER_SALES} otherwise.</p>
 *
 * <p><b>Statements.</b> A fixed number whatever the customer's orders or the SKUs asked: the customer's existence, one
 * statement of this module's figures (schema {@code ordering}), {@link CustomerSalesHistory#lastSold}, and payment's
 * {@link PaymentService#creditPosition}; the margins one statement more.</p>
 */
@Service
public class CustomerSalesHistoryService {

    /** At most this many SKUs may be asked at once; more is 400. */
    public static final int MAX_ASKED_SKUS = 100;

    /**
     * What Sales read.
     *
     * @param completedOrders  the customer's orders sold (contract signed, neither cancelled)
     * @param revenue12m       their net amount (goods and fees before VAT) for contracts signed in the last 12 months
     * @param overdueAmount    what is unpaid on installments past their due date (payment's credit position)
     * @param failedDeliveries delivery failure cases of the customer's orders
     * @param returns          return requests not rejected, cancelled or expired
     * @param skus             the price each SKU asked (or, none asked, each sold most recently) was last sold at
     */
    public record Summary(UUID customerId, long completedOrders, BigDecimal revenue12m, Instant firstOrderAt,
                          Instant latestOrderAt, BigDecimal overdueAmount, boolean hasOverdue, long failedDeliveries,
                          long returns, List<LastSoldSku> skus) {
    }

    /** A SKU's last sale; the three facts null for a SKU never sold to the customer. */
    public record LastSoldSku(String sku, BigDecimal lastSoldUnitPrice, LocalDate lastSoldOn,
                              String lastOrderNumber) {
    }

    /** What the Sales Manager and the Accountant read: each SKU's latest sales with the cost at the time. */
    public record Margins(UUID customerId, List<SkuSales> skus) {
    }

    public record SkuSales(String sku, List<Sale> sales) {
    }

    /**
     * @param costAtTheTime  the unit cost the sale's break was sent with; null for a quote sent before the snapshot
     * @param marginOnPrice  (price - cost) / price in percent, two decimals; null without a cost
     */
    public record Sale(String orderNumber, LocalDate soldOn, BigDecimal unitPrice, BigDecimal costAtTheTime,
                       BigDecimal marginOnPrice) {
    }

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final CustomerSalesHistoryQueries queries;
    private final CustomerSalesHistory history;
    private final PaymentService payments;
    private final CustomerService customers;
    private final CustomerOwnership ownership;
    private final Clock clock;

    CustomerSalesHistoryService(CustomerSalesHistoryQueries queries, CustomerSalesHistory history,
                                PaymentService payments, CustomerService customers, CustomerOwnership ownership,
                                Clock clock) {
        this.queries = queries;
        this.history = history;
        this.payments = payments;
        this.customers = customers;
        this.ownership = ownership;
        this.clock = clock;
    }

    /**
     * The card Sales read (THIET-KE k.5). {@code skus}: the SKUs to show the last price of; null or empty for those sold
     * most recently.
     *
     * @throws BusinessException 403 {@code FORBIDDEN} for a portal customer; 404 {@code CUSTOMER_NOT_FOUND}; 409
     *         {@code CUSTOMER_OWNED_BY_OTHER_SALES}; 400 {@code VALIDATION_FAILED} for a malformed SKU or too many
     */
    @Transactional(readOnly = true)
    public Summary summary(CurrentUser user, UUID customerId, Collection<String> skus) {
        requireReadable(user, customerId);
        List<String> asked = asked(skus);
        LocalDate today = BusinessCalendar.date(clock.instant());
        CustomerSalesHistoryQueries.Summary figures = queries.summary(customerId, today.minusMonths(12));
        List<String> shown = asked.isEmpty() ? figures.recentSkus() : asked;
        Map<String, CustomerSalesHistory.LastSold> last = history.lastSold(customerId, shown);
        List<LastSoldSku> lines = shown.stream().map(sku -> {
            CustomerSalesHistory.LastSold sold = last.get(sku);
            return sold == null ? new LastSoldSku(sku, null, null, null)
                    : new LastSoldSku(sku, sold.unitPrice(), sold.soldOn(), sold.orderNumber());
        }).toList();
        CreditPosition credit = payments.creditPosition(customerId);
        return new Summary(customerId, figures.signedOrders(), figures.revenue12m(), figures.firstOrderAt(),
                figures.latestOrderAt(), credit.overdueAmount() == null ? BigDecimal.ZERO : credit.overdueAmount(),
                credit.hasOverdue(), figures.failedDeliveries(), figures.returns(), lines);
    }

    /**
     * The margins card ({@code sales-customer-history-margins:READ}, checked by the controller): each SKU's latest sales - quotes
     * converted into orders not cancelled - with the cost their break was sent with. {@code skus} null or empty: the
     * SKUs sold most recently.
     */
    @Transactional(readOnly = true)
    public Margins margins(CurrentUser user, UUID customerId, Collection<String> skus) {
        requireReadable(user, customerId);
        List<String> asked = asked(skus);
        List<String> shown = asked.isEmpty()
                ? queries.summary(customerId, BusinessCalendar.date(clock.instant()).minusMonths(12)).recentSkus()
                : asked;
        Map<String, List<Sale>> bySku = new LinkedHashMap<>();
        shown.forEach(sku -> bySku.put(sku, new ArrayList<>()));
        for (CustomerSalesHistoryQueries.Sale sale : queries.sales(customerId, shown)) {
            bySku.computeIfAbsent(sale.sku(), k -> new ArrayList<>()).add(new Sale(sale.orderNumber(), sale.soldOn(),
                    sale.unitPrice(), sale.unitCost(), marginOnPrice(sale.unitPrice(), sale.unitCost())));
        }
        return new Margins(customerId, bySku.entrySet().stream()
                .map(e -> new SkuSales(e.getKey(), List.copyOf(e.getValue()))).toList());
    }

    /** As {@code PriceBand.marginOnPricePercent}: (price - cost) x 100 / price, two decimals, half up. */
    static BigDecimal marginOnPrice(BigDecimal unitPrice, BigDecimal unitCost) {
        if (unitPrice == null || unitCost == null || unitPrice.signum() <= 0) {
            return null;
        }
        return unitPrice.subtract(unitCost).multiply(HUNDRED).divide(unitPrice, 2, RoundingMode.HALF_UP);
    }

    private void requireReadable(CurrentUser user, UUID customerId) {
        ScopeGuards.requireBackOffice(user);
        if (customers.findById(customerId).isEmpty()) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND);
        }
        if (!user.can(OrderPermissions.CUSTOMER_HISTORY_MARGINS, Action.READ)) {
            ownership.requireMayActFor(user, customerId);
        }
    }

    /** The SKUs asked, normalised and distinct, in the order given. */
    private static List<String> asked(Collection<String> skus) {
        if (skus == null || skus.isEmpty()) {
            return List.of();
        }
        List<String> normalised;
        try {
            normalised = skus.stream().filter(s -> s != null && !s.isBlank()).map(s -> new Sku(s).code()).distinct()
                    .toList();
        } catch (IllegalArgumentException malformed) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, malformed.getMessage());
        }
        if (normalised.size() > MAX_ASKED_SKUS) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "At most " + MAX_ASKED_SKUS + " SKUs are asked at once");
        }
        return normalised;
    }
}
