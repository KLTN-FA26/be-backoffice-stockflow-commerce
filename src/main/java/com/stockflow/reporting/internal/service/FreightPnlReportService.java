package com.stockflow.reporting.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.customer.api.CustomerSummaries;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.fulfillment.api.FreightCosts;
import com.stockflow.order.api.FreightCharges;
import com.stockflow.reporting.internal.domain.FreightPnl;
import com.stockflow.reporting.internal.domain.ReportPeriod;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * The freight P&L (VC-15; HOP-DONG-API §1.12, §3.5): per order, the shipping fee the customer was charged against what
 * the vehicles that carried its cartons in the period were booked at - so that the Sales Manager sees where the fee
 * Sales set fell short of the trucks, and the accountant what freight earned. Only what has data: the business keeps no
 * cost of goods, so there is no order profit here (VC-15).
 *
 * <p><b>Where the figures come from.</b> Fulfillment answers the loads dispatched in the period and each order's share
 * of them ({@link FreightCosts}); the order module answers the orders' shipping fees, waivers and lines
 * ({@link FreightCharges}); {@link FreightPnl} does the arithmetic. Each is one batch call - plus one for the cartons
 * of the period's orders that left before it ({@link FreightCosts#firstDeliveredBefore}), so a carton earns its share
 * of the fee once - the customers' names another ({@link CustomerSummaries}), all in one read-only transaction so that
 * the halves are read from one snapshot.
 * Rows are sorted and paged in memory: a row is an order that left in the period, a few hundred at most.</p>
 *
 * <p>The period is business days (Asia/Ho_Chi_Minh), the last 30 by default, at most {@value ReportPeriod#MAX_DAYS}
 * ({@link ReportPeriod}, as every report): a load counts on the day it was dispatched in Vietnam, so a truck that left
 * at 23:30 on the 15th belongs to the 15th whatever the server's zone.</p>
 */
@Service
@Transactional(readOnly = true)
public class FreightPnlReportService {

    /** Worst margin first by default: the report is read to find the orders whose fee did not cover the trucks. */
    static final SortWhitelist SORT = SortWhitelist.of("margin", "feeAllocated", "cost", "orderNumber")
            .withDefault("margin", Sort.Direction.ASC);

    /** One order's row, named. */
    public record Row(FreightPnl.Row figures, String orderNumber, UUID customerId, String customerName) {
    }

    /** A page of rows of the period and the totals of every row. */
    public record Report(LocalDate from, LocalDate to, FreightPnl.Totals totals, PageResponse<Row> rows) {
    }

    private final FreightCosts costs;
    private final FreightCharges charges;
    private final CustomerSummaries customers;
    private final Clock clock;

    FreightPnlReportService(FreightCosts costs, FreightCharges charges, CustomerSummaries customers, Clock clock) {
        this.costs = costs;
        this.charges = charges;
        this.customers = customers;
        this.clock = clock;
    }

    /**
     * @param from       first day, inclusive; null: 29 days before {@code to}
     * @param to         last day, inclusive; null: today
     * @param customerId only this customer's orders; the shares are still of the whole load
     * @throws BusinessException {@code VALIDATION_FAILED} for a period over 366 days or inverted, or a sort outside
     *                           the list; {@code UNSUPPORTED_PARAMETER} for a bad page or size;
     *                           {@code CUSTOMER_NOT_FOUND}
     */
    public Report report(LocalDate from, LocalDate to, UUID customerId, int page, int size, String sort) {
        ReportPeriod period = ReportPeriod.of(from, to, BusinessCalendar.date(clock.instant()));
        Pageable pageable = Pages.of(page, size, SORT.parse(sort));
        if (customerId != null && !customers.summariesOf(List.of(customerId)).containsKey(customerId)) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND, "No customer " + customerId)
                    .localized("error.CUSTOMER_NOT_FOUND");
        }
        Instant start = period.from().atStartOfDay(BusinessCalendar.ZONE).toInstant();
        Instant end = period.to().plusDays(1).atStartOfDay(BusinessCalendar.ZONE).toInstant();

        List<FreightCosts.LoadShare> shares = costs.dispatchedBetween(start, end, customerId);
        Set<UUID> orderIds = new LinkedHashSet<>();
        shares.forEach(s -> orderIds.add(s.orderId()));
        Map<UUID, FreightCharges.Charge> charged = orderIds.isEmpty() ? Map.of() : charges.of(orderIds);
        // Each carton earns its share of the fee once (review fix 2026-12-01): what left before the period counts.
        Map<UUID, Map<UUID, Integer>> before = orderIds.isEmpty() ? Map.of()
                : costs.firstDeliveredBefore(start, orderIds);

        FreightPnl.Result result = FreightPnl.of(shares.stream().map(s -> new FreightPnl.Carriage(s.loadId(),
                s.orderId(), s.bookedPrice(), s.share(), s.shareByCount(), s.cartonsByOrderLine(),
                s.redeliveredByOrderLine(), s.priceUnavailable())).toList(), toCharges(charged), before);

        List<Row> rows = new ArrayList<>(result.rows().size());
        for (FreightPnl.Row figures : result.rows()) {
            FreightCharges.Charge charge = charged.get(figures.orderId());
            rows.add(new Row(figures, charge == null ? null : charge.orderNumber(),
                    charge == null ? null : charge.customerId(), null));
        }
        rows.sort(comparator(pageable.getSort()));
        int first = (int) Math.min(pageable.getOffset(), rows.size());
        int last = Math.min(first + pageable.getPageSize(), rows.size());
        List<Row> onPage = named(rows.subList(first, last));
        return new Report(period.from(), period.to(), result.totals(),
                PageResponse.of(onPage, page, size, rows.size()));
    }

    private static Map<UUID, FreightPnl.Charge> toCharges(Map<UUID, FreightCharges.Charge> charged) {
        Map<UUID, FreightPnl.Charge> out = new HashMap<>();
        charged.forEach((id, c) -> out.put(id, new FreightPnl.Charge(id, c.shippingFeeExclVat(), c.waived(),
                c.lines().stream().map(l -> new FreightPnl.Line(l.orderLineId(), l.perCartonBudget(), l.netCartons()))
                        .toList())));
        return out;
    }

    /** The customers' names of one page, in one call. */
    private List<Row> named(List<Row> page) {
        Set<UUID> ids = new LinkedHashSet<>();
        page.forEach(r -> {
            if (r.customerId() != null) {
                ids.add(r.customerId());
            }
        });
        Map<UUID, CustomerSummary> found = ids.isEmpty() ? Map.of() : customers.summariesOf(ids);
        return page.stream().map(r -> {
            CustomerSummary customer = r.customerId() == null ? null : found.get(r.customerId());
            return new Row(r.figures(), r.orderNumber(), r.customerId(), customer == null ? null : customer.fullName());
        }).toList();
    }

    /** The order asked, then order number and id, so that the rows keep one order from page to page. */
    static Comparator<Row> comparator(Sort sort) {
        Comparator<Row> order = (a, b) -> 0;
        for (Sort.Order by : sort) {
            Function<Row, BigDecimal> amount = switch (by.getProperty()) {
                case "margin" -> r -> r.figures().margin();
                case "feeAllocated" -> r -> r.figures().feeAllocated();
                case "cost" -> r -> r.figures().cost();
                case "orderNumber" -> null;
                default -> throw new IllegalStateException("Not a sort of this report: " + by.getProperty());
            };
            Comparator<Row> one = amount == null
                    ? Comparator.comparing(Row::orderNumber, Comparator.nullsLast(Comparator.naturalOrder()))
                    : Comparator.comparing(amount);
            order = order.thenComparing(by.isDescending() ? one.reversed() : one);
        }
        return order.thenComparing(Row::orderNumber, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(r -> r.figures().orderId());
    }
}
