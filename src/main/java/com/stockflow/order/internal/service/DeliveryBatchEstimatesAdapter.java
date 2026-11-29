package com.stockflow.order.internal.service;

import com.stockflow.order.api.DeliveryBatchEstimates;
import com.stockflow.order.api.OrderService;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link DeliveryBatchEstimates} from what the order page already shows: the batch's state as
 * {@link DeliveryBatchService} works it out for the schedule - so the estimate refuses exactly the batches the page
 * shows as handed over or closed - and its units as {@link OrderService#batchUnits} counts them for the carton check of
 * its pick task. Nothing of either is worked out again here.
 */
@Component
class DeliveryBatchEstimatesAdapter implements DeliveryBatchEstimates {

    private final DeliveryBatchService batches;
    private final OrderService orders;

    DeliveryBatchEstimatesAdapter(DeliveryBatchService batches, OrderService orders) {
        this.batches = batches;
        this.orders = orders;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<BatchToEstimate> batch(UUID orderId, UUID deliveryBatchId) {
        if (orderId == null || deliveryBatchId == null) {
            return Optional.empty();
        }
        // The list's read, not the page's: the same states, without the names a staff page adds to window moves.
        DeliveryBatchService.Schedule schedule = batches.schedules(List.of(orderId)).get(orderId);
        if (schedule == null) {
            return Optional.empty();
        }
        return schedule.batches().stream().filter(b -> b.batchId().equals(deliveryBatchId)).findFirst()
                .map(b -> new BatchToEstimate(b.batchId(), b.seq(), b.state().name(), units(orderId, deliveryBatchId)));
    }

    private Map<UUID, Integer> units(UUID orderId, UUID deliveryBatchId) {
        Map<UUID, Integer> units = new LinkedHashMap<>();
        orders.batchUnits(orderId, deliveryBatchId).forEach((line, n) -> {
            if (n != null && n > 0) {
                units.put(line, n);
            }
        });
        return units;
    }
}
