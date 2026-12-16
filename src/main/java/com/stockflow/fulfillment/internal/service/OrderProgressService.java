package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.fulfillment.internal.domain.OrderProgressSteps;
import com.stockflow.fulfillment.internal.repository.OrderProgressQueries;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderBatchProgress;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * An order's progress by delivery batch, read-only, for Sales and for the customer (quote rework plan §8.2;
 * LUONG-NGHIEP-VU §7.2): the order module's four steps ({@link OrderBatchProgress}) joined with fulfillment's six
 * (picking, carton check, vehicle, the vehicle leaving, on its way, delivered) into the ten of
 * {@link OrderProgressSteps}. Served here because the order module may not read fulfillment, as
 * {@link OrderShippingTracking} is for the vehicles.
 *
 * <p>Sales read it with {@code sales-orders:READ}, never a {@code fulfillment-*} permission: they follow, they do not
 * work the warehouse. The staff view names who holds a waiting step and why a batch is stuck; the customer's groups
 * the ten steps into five stages and has neither (no internal role, no person, no hold reason - a credit hold is not
 * the customer's to read here), only whether a stage waits for them, and no money anywhere. A fixed number of statements whatever the number of batches: each kind of fact is read once for the
 * whole order.</p>
 */
@Service
@Transactional(readOnly = true)
public class OrderProgressService {

    /** Who holds a waiting step: a role and, when one person is named, their name. */
    public record HolderView(String role, String userName) {
    }

    /**
     * A step as the back office reads it.
     *
     * @param at          DONE: when it was done (null when its own fact is missing); CURRENT: since when it waits, when
     *                    known
     * @param expectedAt  the day it is expected (a due day, a producer's expected completion, the window's end)
     * @param holder      CURRENT only: role {@code SALES}, {@code SALES_MANAGER}, {@code ACCOUNTANT}, {@code CUSTOMER},
     *                    {@code PRODUCTION_COORDINATOR}, {@code PRODUCER}, {@code WAREHOUSE} or {@code DRIVER}, and
     *                    the person's name when one is named (picker, checker, driver)
     * @param stuckReason at most one per batch, on the step it stops: {@code HOLD_<reason>} for the order's hold, else
     *                    the step's own ({@code SHIPPING_WAREHOUSE_NOT_CHOSEN}, {@code PRODUCTION_CLOSED_SHORT},
     *                    {@code DELIVERY_FAILED}, {@code DELIVERY_SHORTFALL}), else the type of the batch's oldest
     *                    open delay alert
     */
    public record StepView(String key, String state, Instant at, LocalDate expectedAt, HolderView holder,
                           String stuckReason) {
    }

    /**
     * A delivery batch as the back office reads it. {@code batchId} null and {@code seq} 0: the whole order, which has
     * no delivery batch (a draft order, or one of before the schedule).
     */
    public record BatchView(UUID batchId, int seq, LocalDate windowStart, LocalDate windowEnd, String state,
                            boolean late, List<StepView> steps) {
    }

    /** The back office's view of an order's progress. */
    public record Progress(UUID orderId, String orderNumber, String orderStatus, List<BatchView> batches) {
    }

    /**
     * A stage as the customer reads it - the ten steps grouped into five (LUONG-NGHIEP-VU §7.2, "bản rút gọn"):
     * {@code CONTRACT}, {@code PAYMENT}, {@code PREPARING} (production, receiving, picking, carton check, vehicle),
     * {@code SHIPPING} (leaving, on its way), {@code DELIVERED}. No holder, no reason, no person.
     *
     * @param yourTurn the stage waits for the customer: a contract to sign, money to pay, a day to name for goods kept
     */
    public record CustomerStageView(String key, String state, Instant at, LocalDate expectedAt, boolean yourTurn) {
    }

    /** A delivery batch as the customer reads it; {@code batchId} null and {@code seq} 0 for the whole order. */
    public record CustomerBatchView(UUID batchId, int seq, LocalDate windowStart, LocalDate windowEnd, boolean late,
                                    List<CustomerStageView> stages) {
    }

    /** The customer's view of their own order's progress. */
    public record CustomerProgress(UUID orderId, String orderNumber, List<CustomerBatchView> batches) {
    }

    /** The steps of one batch, before names are read. */
    private record Judged(OrderBatchProgress.Batch batch, List<OrderProgressSteps.Step> steps) {
    }

    private final OrderBatchProgress orders;
    private final OrderProgressQueries queries;
    private final CustomerService customers;
    private final IdentityService identities;

    public OrderProgressService(OrderBatchProgress orders, OrderProgressQueries queries, CustomerService customers,
                                IdentityService identities) {
        this.orders = orders;
        this.queries = queries;
        this.customers = customers;
        this.identities = identities;
    }

    /**
     * The back office's view. A caller limited to warehouses (the warehouse manager) reads an order of theirs only.
     *
     * @throws BusinessException {@code NOT_FOUND} for no such order, or one outside the caller's warehouses
     */
    public Progress staff(UUID orderId, CurrentUser user) {
        OrderBatchProgress.Progress order = orders.of(orderId, warehouseLimit(user))
                .orElseThrow(() -> notFound(orderId));
        List<Judged> judged = judge(order);
        Set<UUID> people = new HashSet<>();
        judged.forEach(j -> j.steps().stream().map(OrderProgressSteps.Step::holder).filter(Objects::nonNull)
                .map(OrderProgressSteps.Holder::userId).filter(Objects::nonNull).forEach(people::add));
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identities.displayNames(people);
        return new Progress(order.orderId(), order.orderNumber(), order.orderStatus(), judged.stream()
                .map(j -> new BatchView(j.batch().batchId(), j.batch().seq(), j.batch().windowStart(),
                        j.batch().windowEnd(), j.batch().state(), j.batch().late(), j.steps().stream()
                        .map(s -> new StepView(s.key().name(), s.state().name(), s.at(), s.expectedAt(),
                                holder(s.holder(), names), s.stuckReason())).toList()))
                .toList());
    }

    /**
     * The customer's view of one of their own orders; the customer is the one signed in.
     *
     * @throws BusinessException {@code CUSTOMER_NOT_FOUND} for a sign-in without a customer; {@code NOT_FOUND} for
     *         another customer's order, a DRAFT one (Sales' work, 17 §5.2), or none
     */
    public CustomerProgress mine(UUID orderId, CurrentUser user) {
        CustomerSummary customer = customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND));
        OrderBatchProgress.Progress order = orders.of(orderId, null)
                .filter(o -> customer.customerId().equals(o.customerId()))
                .filter(o -> !"DRAFT".equals(o.orderStatus()))
                .orElseThrow(() -> notFound(orderId));
        return new CustomerProgress(order.orderId(), order.orderNumber(), judge(order).stream()
                .map(j -> new CustomerBatchView(j.batch().batchId(), j.batch().seq(), j.batch().windowStart(),
                        j.batch().windowEnd(), j.batch().late(), OrderProgressSteps.forCustomer(j.steps()).stream()
                        .map(s -> new CustomerStageView(s.stage().name(), s.state().name(), s.at(), s.expectedAt(),
                                s.yourTurn())).toList()))
                .toList());
    }

    private List<Judged> judge(OrderBatchProgress.Progress order) {
        // Every pick and shipment of the order, by batch (a null batch: an order handed over whole); the batch's own
        // and those carrying its goods again are told apart by their flag.
        Map<UUID, List<OrderProgressSteps.Pick>> picks = new HashMap<>();
        queries.picks(order.orderId()).forEach(p -> picks.computeIfAbsent(p.batchId(), id -> new ArrayList<>())
                .add(p.pick()));
        Map<UUID, List<OrderProgressSteps.Leg>> legs = new HashMap<>();
        queries.legs(order.orderId()).forEach(l -> legs.computeIfAbsent(l.batchId(), id -> new ArrayList<>())
                .add(l.leg()));
        return order.batches().stream().map(b -> new Judged(b, OrderProgressSteps.of(order, b,
                picks.getOrDefault(b.batchId(), List.of()), legs.getOrDefault(b.batchId(), List.of())))).toList();
    }

    private static HolderView holder(OrderProgressSteps.Holder holder, Map<UUID, String> names) {
        if (holder == null) {
            return null;
        }
        String name = holder.userId() != null && names.containsKey(holder.userId()) ? names.get(holder.userId())
                : holder.name();
        return new HolderView(holder.party().name(), name);
    }

    /** The warehouses the caller is limited to (scope WAREHOUSE), or null when they are not limited. */
    static Set<UUID> warehouseLimit(CurrentUser user) {
        if (user == null || user.scope() != DataScope.WAREHOUSE) {
            return null;
        }
        return user.warehouseIds() == null ? Set.of() : Set.copyOf(user.warehouseIds());
    }

    private static BusinessException notFound(UUID orderId) {
        return new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId);
    }
}
