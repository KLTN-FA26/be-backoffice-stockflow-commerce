package com.stockflow.order.internal.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Every night (Saigon), on one instance at a time: retires the plate sets of SKUs taken off sale for good that were
 * kept because an order still needed them when the SKU ended (SOAT-CODE-2 #4; {@link PlateSetService#skuRetired}).
 * The event of the SKU's end is heard once; the orders finish later, one by one, and nothing announces the last. A
 * separate bean so each SKU goes through the service's transactional proxy in a transaction of its own; the method is
 * public because a non-public {@code @Scheduled} method is not advised by the scheduler lock.
 */
@Component
class PlateSetSkuRetirementJob {

    private static final Logger log = LoggerFactory.getLogger(PlateSetSkuRetirementJob.class);

    private final PlateSetService plateSets;

    PlateSetSkuRetirementJob(PlateSetService plateSets) {
        this.plateSets = plateSets;
    }

    @Scheduled(cron = "${stockflow.order.plate-set.sku-retirement-cron:0 40 1 * * *}", zone = "Asia/Ho_Chi_Minh")
    @SchedulerLock(name = "order.plateSetSkuRetirement", lockAtMostFor = "PT10M", lockAtLeastFor = "PT10S")
    public void retire() {
        for (String sku : plateSets.obsoleteSkusWithLiveSets()) {
            try {
                plateSets.skuRetired(sku);
            } catch (RuntimeException e) {
                // One SKU that cannot be retired tonight must not keep the others' sets alive: tried again tomorrow.
                log.warn("Plate sets of SKU {} were not retired tonight", sku, e);
            }
        }
    }
}
