package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.OrderShipmentJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** The shipments of orders, as the order module records them (G3-2). Package-private: the aggregate owns them. */
interface OrderShipmentJpaRepository extends JpaRepository<OrderShipmentJpaEntity, UUID> {

    List<OrderShipmentJpaEntity> findByOrderIdOrderByHandedOverAtAscIdAsc(UUID orderId);

    List<OrderShipmentJpaEntity> findByOrderIdIn(Collection<UUID> orderIds);

    /** The orders' shipments with their quantities in one statement, not one more per shipment. */
    @Query("select distinct s from OrderShipmentJpaEntity s left join fetch s.quantities where s.orderId in :ids")
    List<OrderShipmentJpaEntity> findWithQuantitiesByOrderIdIn(@Param("ids") Collection<UUID> orderIds);

    /** The ids of these orders that have a shipment (WF4-PF-STATUS: a list row tells a partial order by it). */
    @Query("select distinct s.orderId from OrderShipmentJpaEntity s where s.orderId in :orderIds")
    List<UUID> findOrderIdsWithShipments(@Param("orderIds") Collection<UUID> orderIds);

    /**
     * P5: the cartons of a line the customer received from a shipment delivered with exceptions. A native write: the
     * shipment's lines are an element collection of units ({@code quantities}), written once at the handover.
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @Query(value = "UPDATE ordering.order_shipment_line SET received_cartons = :cartons "
            + "WHERE shipment_id = :shipmentId AND order_line_id = :lineId "
            + "AND received_cartons IS DISTINCT FROM :cartons", nativeQuery = true)
    int recordReceivedCartons(@Param("shipmentId") UUID shipmentId, @Param("lineId") UUID lineId,
                              @Param("cartons") int cartons);

    /**
     * P6: the cartons of a line its shipment no longer records as received - the shipment's result corrected away from
     * DELIVERED_WITH_EXCEPTIONS ({@code tg_order_shipment_received_cleared} checks none is left at commit).
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @Query(value = "UPDATE ordering.order_shipment_line SET received_cartons = NULL "
            + "WHERE shipment_id = :shipmentId AND received_cartons IS NOT NULL", nativeQuery = true)
    int clearReceivedCartons(@Param("shipmentId") UUID shipmentId);

    /** P6: the cartons received per line of the order's shipments delivered with exceptions. */
    @Query(value = "SELECT l.shipment_id AS shipmentId, l.order_line_id AS orderLineId, l.received_cartons AS cartons "
            + "FROM ordering.order_shipment_line l JOIN ordering.order_shipment s ON s.id = l.shipment_id "
            + "WHERE s.order_id = :orderId AND l.received_cartons IS NOT NULL", nativeQuery = true)
    List<ReceivedCartons> findReceivedCartonsOfOrder(@Param("orderId") UUID orderId);

    /** One line's cartons received. */
    interface ReceivedCartons {
        UUID getShipmentId();

        UUID getOrderLineId();

        Integer getCartons();
    }
}
