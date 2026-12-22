package com.stockflow.assistant.internal.service;

import com.stockflow.assistant.internal.domain.BusinessDate;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.ProductionOrderQueries;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The Production Coordinator's follow-ups (contract 3.3): the production orders to chase
 * - late, at risk, or due within {@value #DUE_WITHIN_DAYS} days - the most urgent first, each with the delivery batch
 * and customer it holds up.
 *
 * <p><b>The list is code</b> ({@link ProductionOrderQueries#followUps}: the delay alerts' rules on today's dates, the
 * screen's warehouse rule). The sales order and its customer are named only to a caller who may read orders
 * ({@code sales-orders:READ}), as the order list names them; to anyone else the batch is its window.</p>
 */
@Service
public class ProductionFollowUps {

    /** "Due within 3 days" (contract 3.3). */
    static final int DUE_WITHIN_DAYS = 3;

    /** Rows one list returns: a coordinator's day, not a report. */
    static final int LIMIT = ProductionOrderQueries.MAX_ORDERS;

    private final ProductionOrderQueries productionOrders;
    private final CustomerService customers;
    private final Clock clock;

    ProductionFollowUps(ProductionOrderQueries productionOrders, CustomerService customers, Clock clock) {
        this.productionOrders = productionOrders;
        this.customers = customers;
        this.clock = clock;
    }

    /** The follow-up list for {@code user}; run inside the production orders screen's guard. */
    public FollowUpList list(CurrentUser user) {
        LocalDate today = BusinessDate.of(clock.instant());
        PageResponse<ProductionOrderQueries.FollowUp> page = productionOrders.followUps(today, DUE_WITHIN_DAYS, null,
                LIMIT);
        boolean namesOrders = user != null && user.can(ToolPermissions.SALES_ORDERS, Action.READ);
        // G-2 / B6: who prints only for production-dispatch:READ, as the production order screens send it.
        boolean namesProducers = user != null && user.can(ToolPermissions.PRODUCTION_DISPATCH, Action.READ);
        Map<UUID, CustomerLabel> names = namesOrders ? names(page.items()) : Map.of();
        List<Item> items = page.items().stream().map(followUp -> item(followUp, namesOrders, namesProducers, names))
                .toList();
        return new FollowUpList(today, items, page.totalElements(), page.totalElements() > items.size());
    }

    private static Item item(ProductionOrderQueries.FollowUp followUp, boolean namesOrders, boolean namesProducers,
                             Map<UUID, CustomerLabel> names) {
        ProductionOrderQueries.ProductionOrderRow order = followUp.order();
        CustomerLabel customer = followUp.customerId() == null ? null : names.get(followUp.customerId());
        Affected affects = new Affected(namesOrders ? order.salesOrderNumber() : null, order.deliveryBatchSeq(),
                customer == null ? null : customer.name(), followUp.batchWindowStart(), followUp.batchWindowEnd());
        return new Item(order.id(), order.code(), namesProducers ? order.producerName() : null, order.status(), followUp.reason().name(),
                order.expectedCompletionDate(), order.needByDate(), followUp.daysLate(), order.cartons(),
                order.receivedCartons(), List.of(affects), priorityOf(followUp.reason()),
                WorkLinks.productionOrder(order.id()));
    }

    /** HIGH: past a day someone gave; MEDIUM: the producer's day is after the need-by day; LOW: due soon. */
    static String priorityOf(ProductionOrderQueries.FollowUpReason reason) {
        return switch (reason) {
            case LATE, PRODUCER_OVERDUE -> "HIGH";
            case AT_RISK -> "MEDIUM";
            case DUE_SOON, NONE -> "LOW";
        };
    }

    private Map<UUID, CustomerLabel> names(List<ProductionOrderQueries.FollowUp> followUps) {
        List<UUID> ids = followUps.stream().map(ProductionOrderQueries.FollowUp::customerId).filter(Objects::nonNull)
                .distinct().toList();
        return ids.isEmpty() ? Map.of() : customers.labels(ids);
    }

    /**
     * @param total     every production order to chase
     * @param truncated more than {@value #LIMIT}: the rest are on the production orders screen
     */
    public record FollowUpList(LocalDate today, List<Item> items, long total, boolean truncated) {
    }

    /**
     * @param producer who prints it; null for a caller without {@code production-dispatch:READ} (G-2, B6)
     * @param reason   LATE, PRODUCER_OVERDUE, AT_RISK or DUE_SOON
     * @param daysLate past the need-by day (LATE) or the producer's day (PRODUCER_OVERDUE); null otherwise
     * @param priority HIGH, MEDIUM or LOW
     */
    public record Item(UUID productionOrderId, String code, String producer, String status, String reason,
                       LocalDate expectedCompletion, LocalDate neededBy, Integer daysLate, int cartons,
                       int receivedCartons, List<Affected> affects, String priority, String href) {
    }

    /**
     * What a production order holds up: its delivery batch. {@code orderNumber} and {@code customerName} are null for a
     * caller who may not read orders.
     */
    public record Affected(String orderNumber, Integer batchSeq, String customerName, LocalDate windowStart,
                           LocalDate windowEnd) {
    }

}
