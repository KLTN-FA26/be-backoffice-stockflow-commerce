package com.stockflow.order.internal.repository;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.UUID;

/**
 * Stamps orders as changed now, for news that does not touch the order row (see {@code OrderActivityListener}).
 *
 * <p>Now, not the time the fact carries: a receipt dated last Tuesday, entered this morning, is something that
 * happened to the order this morning, and the list is read as "what moved last".</p>
 */
@Component
public class OrderTouch {

    private final OrderJpaRepository orders;
    private final Clock clock;

    OrderTouch(OrderJpaRepository orders, Clock clock) {
        this.orders = orders;
        this.clock = clock;
    }

    /** Null and repeated ids are ignored; an id that is no order is a no-op. */
    @Transactional
    public void touch(Collection<UUID> orderIds) {
        var ids = new LinkedHashSet<UUID>();
        orderIds.stream().filter(Objects::nonNull).forEach(ids::add);
        if (!ids.isEmpty()) {
            orders.touch(ids, clock.instant());
        }
    }
}
