package com.stockflow.order.internal.repository;

import com.stockflow.inventory.spi.PrintingWorkshops;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.WorkshopRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The order module's answer to {@link PrintingWorkshops}: the lot trace report names the workshop a lot was printed at. */
@Component
class PrintingWorkshopsAdapter implements PrintingWorkshops {

    private final ProductionOrderRepository productionOrders;
    private final WorkshopRepository workshops;

    PrintingWorkshopsAdapter(ProductionOrderRepository productionOrders, WorkshopRepository workshops) {
        this.productionOrders = productionOrders;
        this.workshops = workshops;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Workshop> workshopsOf(Collection<UUID> productionOrderIds) {
        List<ProductionOrder> found = productionOrders.findAllById(productionOrderIds);
        var printing = workshops.findAll(found.stream().map(ProductionOrder::workshopId).toList());
        Map<UUID, Workshop> named = new HashMap<>();
        found.forEach(p -> {
            var workshop = printing.get(p.workshopId());
            named.put(p.id(), new Workshop(workshop.id(), workshop.code(),
                    p.workshopName() != null ? p.workshopName() : workshop.name()));
        });
        return named;
    }
}
