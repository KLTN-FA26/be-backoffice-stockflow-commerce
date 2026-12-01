package com.stockflow.order.internal.service;

import com.stockflow.inventory.api.ReturnedShipmentCases;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Answers inventory's {@link ReturnedShipmentCases} (WF-05, kltn-docs 17 §4.15): the case of each shipment whose
 * cartons stand in quarantine or are put away again. No data scope of its own - the warehouse reading its own cartons
 * reads only the cases they name, as {@code ReturnRequestLookupService.rmaNumbers}.
 */
@Service
@Transactional(readOnly = true)
class ReturnedShipmentCaseLookup implements ReturnedShipmentCases {

    private final DeliveryFailureCases cases;

    ReturnedShipmentCaseLookup(DeliveryFailureCases cases) {
        this.cases = cases;
    }

    @Override
    public Map<UUID, ShipmentCase> casesOf(Collection<UUID> shipmentIds) {
        return cases.casesOfShipments(shipmentIds).entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                entry -> new ShipmentCase(entry.getValue().caseId(), entry.getValue().status().name())));
    }
}
