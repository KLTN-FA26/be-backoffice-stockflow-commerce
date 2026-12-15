package com.stockflow.order.internal.service;

import com.stockflow.notification.api.SalesOrderDirectory;
import com.stockflow.order.internal.repository.OrderOnBehalfActions;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/** The order module's answer to {@link SalesOrderDirectory}: one statement over the order's own row. */
@Service
@Transactional(readOnly = true)
class SalesOrderDirectoryAdapter implements SalesOrderDirectory {

    private final OrderOnBehalfActions orders;

    SalesOrderDirectoryAdapter(OrderOnBehalfActions orders) {
        this.orders = orders;
    }

    @Override
    public Optional<String> orderNumber(UUID orderId) {
        if (orderId == null) {
            return Optional.empty();
        }
        return orders.orderFacts(orderId).map(OrderOnBehalfActions.OrderFacts::orderNumber);
    }
}
