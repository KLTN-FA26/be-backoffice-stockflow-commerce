package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ShortfallCard;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Every morning, on one instance at a time (P7b; GT-19, GT-27): shortfall cards past their day to choose are reduced
 * for the customer under a contract of the rule, and Sales are reminded of those under a contract from before it. The
 * delivery failure cases past their answer period are reminded by {@code SalesFollowUpJob} (P7a extended its query to
 * them). A bean of its own so the calls go through the services' proxies; public, or the lock would not advise it.
 */
@Component
class ShortfallCardJob {

    private static final Logger log = LoggerFactory.getLogger(ShortfallCardJob.class);

    private final ShortfallCardService cards;
    private final SalesFollowUpService followUps;
    private final OrderRepository orders;

    ShortfallCardJob(ShortfallCardService cards, SalesFollowUpService followUps, OrderRepository orders) {
        this.cards = cards;
        this.followUps = followUps;
        this.orders = orders;
    }

    @Scheduled(cron = "${stockflow.order.shortfall-cards.cron:0 15 6 * * *}", zone = "Asia/Ho_Chi_Minh")
    @SchedulerLock(name = "order.shortfallCards", lockAtMostFor = "PT30M", lockAtLeastFor = "PT10S")
    public void run() {
        List<ShortfallCard> remind = cards.expireOverdue();
        Map<UUID, UUID> customers = new HashMap<>();
        Map<UUID, String> numbers = new HashMap<>();
        remind.forEach(card -> orders.findById(new OrderId(card.orderId())).ifPresent(order -> {
            customers.put(card.orderId(), order.customerId());
            numbers.put(card.orderId(), order.orderNumber().value());
        }));
        int told = followUps.remindShortfallsOverdue(remind, customers, numbers);
        if (told > 0) {
            log.info("Shortfall cards: {} overdue under a contract from before the rule, {} notice(s)", remind.size(),
                    told);
        }
    }
}
