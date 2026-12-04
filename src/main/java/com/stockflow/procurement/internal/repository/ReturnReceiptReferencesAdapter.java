package com.stockflow.procurement.internal.repository;

import com.stockflow.fulfillment.api.ShipmentCartons;
import com.stockflow.inventory.spi.ReturnReceiptReferences;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Inventory's question of {@code inventory :: spi} for a returned carton (WF-05): the return receipt it came back on,
 * by number, with the order and the shipment or return request it received. One query for the receipts, one for the
 * shipments' codes ({@code fulfillment :: api}).
 */
@Repository
class ReturnReceiptReferencesAdapter implements ReturnReceiptReferences {

    private final EntityManager entityManager;
    private final ShipmentCartons shipments;

    ReturnReceiptReferencesAdapter(EntityManager entityManager, ShipmentCartons shipments) {
        this.entityManager = entityManager;
        this.shipments = shipments;
    }

    @Override
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public Map<UUID, Receipt> receiptsOf(Collection<UUID> returnReceiptIds) {
        List<UUID> wanted = returnReceiptIds.stream().filter(Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) {
            return Map.of();
        }
        // ReturnReceiptJpaEntity reads only receipt_type = 'RETURN' rows (@SQLRestriction).
        List<Object[]> rows = entityManager.createQuery("""
                        select r.id, r.receiptNumber, r.customerOrderId, r.returnShipmentId, r.returnRequestId,
                               r.confirmedAt
                          from ReturnReceiptJpaEntity r where r.id in :ids""", Object[].class)
                .setParameter("ids", wanted).getResultList();
        Map<UUID, String> codes = shipments.codesOf(rows.stream().map(row -> (UUID) row[3])
                .filter(Objects::nonNull).collect(Collectors.toSet()));
        Map<UUID, Receipt> receipts = new HashMap<>();
        for (Object[] row : rows) {
            UUID shipmentId = (UUID) row[3];
            receipts.put((UUID) row[0], new Receipt((UUID) row[0], (String) row[1], (UUID) row[2], shipmentId,
                    shipmentId == null ? null : codes.get(shipmentId), (UUID) row[4], (Instant) row[5]));
        }
        return receipts;
    }
}
