package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.entity.WorkshopJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * The workshops with their print methods in one statement: a production order is sent outside a transaction, where the lazy
 * collection could not be read afterwards.
 */
interface WorkshopJpaRepository extends BaseJpaRepository<WorkshopJpaEntity> {

    @Query("select distinct w from WorkshopJpaEntity w left join fetch w.printMethods where w.id in :ids")
    List<WorkshopJpaEntity> findWithPrintMethods(@Param("ids") Collection<UUID> ids);

    @Query("""
            select distinct w from WorkshopJpaEntity w left join fetch w.printMethods
             where w.warehouseId in :warehouseIds and w.status = :status order by w.code""")
    List<WorkshopJpaEntity> findOfWarehouses(@Param("warehouseIds") Collection<UUID> warehouseIds,
                                             @Param("status") Workshop.Status status);

    @Query("select distinct w from WorkshopJpaEntity w left join fetch w.printMethods order by w.code")
    List<WorkshopJpaEntity> findAllWithPrintMethods();

    /** Each of {@code methodIds} some workshop prints, with how many warehouses have one: {@code [UUID, Long]} rows. */
    @Query("""
            select m.printMethodId, count(distinct w.warehouseId) from WorkshopJpaEntity w join w.printMethods m
             where m.printMethodId in :methodIds group by m.printMethodId""")
    List<Object[]> countWarehousesByPrintMethod(@Param("methodIds") Collection<UUID> methodIds);

    /** {@code [drafts, printing, plateSets]}, one row ({@link com.stockflow.order.internal.domain.WorkshopRepository.Usage}). */
    @Query(nativeQuery = true, value = """
            SELECT (SELECT count(*) FROM ordering.production_order
                     WHERE workshop_id = :id AND status IN ('DRAFT', 'PENDING_APPROVAL')),
                   (SELECT count(*) FROM ordering.production_order
                     WHERE workshop_id = :id
                       AND status NOT IN ('DRAFT', 'PENDING_APPROVAL', 'RECEIVED', 'CANCELLED', 'CLOSED')),
                   (SELECT count(*) FROM ordering.plate_set WHERE holder_workshop_id = :id AND status <> 'RETIRED')""")
    List<Object[]> usageOf(@Param("id") UUID id);

    /**
     * {@code [workshopId, productionOrders, cartons, awaitingReceipt, received, remaining]} rows. The handovers are summed
     * per line before the join: a line with two of them must not count its own cartons twice.
     */
    @Query(nativeQuery = true, value = """
            SELECT p.workshop_id, count(DISTINCT p.id), sum(l.cartons), sum(coalesce(h.cartons, 0)),
                   sum(l.received_cartons),
                   sum(greatest(l.cartons - coalesce(h.cartons, 0) - l.received_cartons, 0))
              FROM ordering.production_order p
              JOIN ordering.production_order_line l ON l.production_order_id = p.id
              LEFT JOIN (SELECT rl.production_order_line_id, sum(rl.cartons) AS cartons
                           FROM ordering.production_order_receipt r
                           JOIN ordering.production_order_receipt_line rl ON rl.goods_receipt_id = r.goods_receipt_id
                          WHERE r.status = 'DRAFT'
                          GROUP BY rl.production_order_line_id) h ON h.production_order_line_id = l.id
             WHERE p.status NOT IN ('DRAFT', 'PENDING_APPROVAL', 'RECEIVED', 'CANCELLED', 'CLOSED')
             GROUP BY p.workshop_id""")
    List<Object[]> progress();
}
