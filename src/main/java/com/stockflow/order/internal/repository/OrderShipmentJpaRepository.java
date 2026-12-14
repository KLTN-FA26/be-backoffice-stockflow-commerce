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

    /**
     * P6, P7c: the cartons received, reduced and made up per line of the orders' shipments delivered with exceptions -
     * every line of them, one statement for all the orders.
     */
    @Query(value = "SELECT s.order_id AS orderId, l.shipment_id AS shipmentId, l.order_line_id AS orderLineId, "
            + "l.received_cartons AS cartons, l.reduced_cartons AS reduced, l.made_up_cartons AS madeUp "
            + "FROM ordering.order_shipment_line l JOIN ordering.order_shipment s ON s.id = l.shipment_id "
            + "WHERE s.order_id IN (:orderIds) AND s.status = 'DELIVERED_WITH_EXCEPTIONS'", nativeQuery = true)
    List<ReceivedCartons> findShortfallFactsOfOrders(@Param("orderIds") Collection<UUID> orderIds);

    /** One line's cartons received (null when not recorded), reduced and made up. */
    interface ReceivedCartons {
        UUID getOrderId();

        UUID getShipmentId();

        UUID getOrderLineId();

        Integer getCartons();

        Integer getReduced();

        Integer getMadeUp();
    }

    /**
     * P7c: the missing cartons of a line of a delivery with exceptions reduced and made up, as the order says. A native
     * write, as {@link #recordReceivedCartons}; {@code tg_order_shipment_line_settled} checks them against the cards at
     * commit.
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @Query(value = "UPDATE ordering.order_shipment_line SET reduced_cartons = :reduced, made_up_cartons = :madeUp "
            + "WHERE shipment_id = :shipmentId AND order_line_id = :lineId "
            + "AND (reduced_cartons <> :reduced OR made_up_cartons <> :madeUp)", nativeQuery = true)
    int recordSettledCartons(@Param("shipmentId") UUID shipmentId, @Param("lineId") UUID lineId,
                             @Param("reduced") int reduced, @Param("madeUp") int madeUp);
}
