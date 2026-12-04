package com.stockflow.order.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.order.api.FreightPnlReport;
import com.stockflow.order.internal.domain.FreightBudgetMath;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.repository.FreightPnlQuery;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The freight P&L report (owner decision 2026-12-04): the order's freight margin ({@link OrderFreightMarginService}),
 * over the orders whose contract was signed in the months asked. The totals and the page's order ids come from
 * {@link FreightPnlQuery} (one statement each); the page's rows are then worked out by the very computation the
 * order's own endpoint answers with, from its orders read together ({@code findAllForReading}) and its quotes' SENT
 * budget rows read together ({@code sentBudgets}) - a fixed number of statements whatever the page holds.
 *
 * <p>No customer ownership check per row (14 BR-25 guards acting for a customer): the report is the Sales Manager's,
 * the accountant's and the administrator's, who read every customer's.</p>
 */
@Service
class FreightPnlReportService implements FreightPnlReport {

    static final SortWhitelist SORT = SortWhitelist.of("margin", "marginPercent", "shippingFeeCharged",
            "vehicleBudget", "contractSignedOn", "orderNumber").withDefault("margin", Sort.Direction.ASC);

    private final FreightPnlQuery query;
    private final OrderRepository orders;
    private final QuoteShippingEstimateService estimates;

    FreightPnlReportService(FreightPnlQuery query, OrderRepository orders, QuoteShippingEstimateService estimates) {
        this.query = query;
        this.orders = orders;
        this.estimates = estimates;
    }

    @Override
    @Transactional(readOnly = true)
    public Report report(YearMonth from, YearMonth to, UUID customerId, int page, int size, String sort) {
        requirePeriod(from, to);
        Pageable pageable = Pages.of(page, size, SORT.parse(sort));
        LocalDate start = from.atDay(1);
        LocalDate until = to.plusMonths(1).atDay(1);

        FreightPnlQuery.Totals sums = query.totals(start, until, customerId);
        BigDecimal margin = sums.budget() == null ? null : sums.margin();
        Totals totals = new Totals(sums.charged(), sums.cost(), sums.budget(), margin,
                margin == null ? null : FreightBudgetMath.differencePercent(sums.budget().add(margin), sums.budget()),
                sums.orders());

        List<FreightPnlQuery.SortBy> by = new ArrayList<>();
        pageable.getSort().forEach(o -> by.add(new FreightPnlQuery.SortBy(o.getProperty(), o.isAscending())));
        List<FreightPnlQuery.Ref> refs = query.page(start, until, customerId, by, pageable.getOffset(),
                pageable.getPageSize());
        Map<UUID, Order> byId = new HashMap<>();
        orders.findAllForReading(refs.stream().map(FreightPnlQuery.Ref::orderId).toList())
                .forEach(order -> byId.put(order.id().value(), order));
        Map<UUID, QuoteShippingEstimateService.SentBudget> sent = estimates.sentBudgets(
                refs.stream().map(FreightPnlQuery.Ref::quoteId).filter(Objects::nonNull).toList());
        List<Row> rows = new ArrayList<>();
        for (FreightPnlQuery.Ref ref : refs) {
            Order order = byId.get(ref.orderId());
            if (order == null) {
                continue;
            }
            OrderFreightMarginService.Margin m = OrderFreightMarginService.margin(order, ref.quoteId(),
                    ref.quoteId() == null ? null : sent.get(ref.quoteId()));
            rows.add(new Row(m.orderId(), m.orderNumber(), order.customerId(), ref.signedOn(), m.quoteId(),
                    m.quoteRevision(), m.budgetStatus(), m.notPricedReason(), m.contingencyPercent(),
                    m.shippingFeeCharged(), m.vehicleCost(), m.vehicleBudget(), m.distanceFee(), m.margin(),
                    m.marginPercent(), m.batches().stream().map(b -> new Batch(b.batchNo(), b.charged(),
                            b.vehicleCost(), b.vehicleBudget(), b.distanceFee(), b.margin())).toList()));
        }
        return new Report(from, to, totals, PageResponse.of(rows, page, size, sums.orders()));
    }

    /** From and to both given, to not before from, at most {@link #MAX_MONTHS} months counting both. */
    static void requirePeriod(YearMonth from, YearMonth to) {
        if (from == null || to == null || to.isBefore(from) || from.plusMonths(MAX_MONTHS - 1L).isBefore(to)) {
            String shown = (from == null ? "?" : from.toString()) + " - " + (to == null ? "?" : to.toString());
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The period runs from a month to the same or a "
                    + "later one, at most " + MAX_MONTHS + " months: " + shown,
                    List.of(FieldError.localized("to", "At most " + MAX_MONTHS + " months, not before from",
                            "FreightPnlPeriod", "refusal.report.freightPnl.period", MAX_MONTHS)))
                    .localized("refusal.report.freightPnl.period", MAX_MONTHS);
        }
    }
}
