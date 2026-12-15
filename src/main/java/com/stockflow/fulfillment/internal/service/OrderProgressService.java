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
 * work the warehouse. The staff view names who holds a waiting step and why a batch is stuck; the customer's has
 * neither (no internal role, no person, no hold reason - a credit hold is not the customer's to read here) and no
 * money anywhere. A fixed number of statements whatever the number of batches: each kind of fact is read once for the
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
     * @param holder      CURRENT only
     * @param stuckReason on the first waiting step only: {@code HOLD_<reason>} for the order's hold, else the type of
     *                    the batch's oldest open delay alert, else {@code DELIVERY_FAILED}
     */
    public record StepView(String key, String state, Instant at, LocalDate expectedAt, HolderView holder,
                           String stuckReason) {
    }

    /** A delivery batch as the back office reads it. */
    public record BatchView(UUID batchId, int seq, LocalDate windowStart, LocalDate windowEnd, String state,
                            boolean late, List<StepView> steps) {
    }

    /** The back office's view of an order's progress. */
    public record Progress(UUID orderId, String orderNumber, String orderStatus, List<BatchView> batches) {
    }

    /** A step as the customer reads it: no holder, no reason. */
    public record CustomerStepView(String key, String state, Instant at, LocalDate expectedAt) {
    }

    /** A delivery batch as the customer reads it. */
    public record CustomerBatchView(UUID batchId, int seq, LocalDate windowStart, LocalDate windowEnd, boolean late,
                                    List<CustomerStepView> steps) {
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
                        j.batch().windowEnd(), j.batch().late(), j.steps().stream()
                        .map(s -> new CustomerStepView(s.key().name(), s.state().name(), s.at(), s.expectedAt()))
                        .toList()))
                .toList());
    }

    private List<Judged> judge(OrderBatchProgress.Progress order) {
        if (order.batches().isEmpty()) {
            return List.of();
        }
        Map<UUID, OrderProgressSteps.Pick> picks = new HashMap<>();
        // The latest pick of a batch is its own: an earlier one was cancelled (left out) or there is one.
        queries.picks(order.orderId()).forEach(p -> picks.put(p.batchId(), p.pick()));
        Map<UUID, List<OrderProgressSteps.Leg>> legs = new HashMap<>();
        queries.legs(order.orderId()).forEach(l -> legs.computeIfAbsent(l.batchId(), id -> new ArrayList<>())
                .add(l.leg()));
        return order.batches().stream().map(b -> new Judged(b, OrderProgressSteps.of(order, b,
                picks.get(b.batchId()), legs.getOrDefault(b.batchId(), List.of())))).toList();
    }

    private static HolderView holder(OrderProgressSteps.Holder holder, Map<UUID, String> names) {
        if (holder == null) {
            return null;
        }
        String name = holder.userId() != null && names.containsKey(holder.userId()) ? names.get(holder.userId())
                : holder.name();
        return new HolderView(holder.role().name(), name);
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
