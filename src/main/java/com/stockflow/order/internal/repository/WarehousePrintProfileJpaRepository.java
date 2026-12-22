package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.WarehousePrintProfileJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

interface WarehousePrintProfileJpaRepository extends BaseJpaRepository<WarehousePrintProfileJpaEntity> {

    /**
     * The profiles with their print methods in one statement: a production order is sent outside a transaction, where
     * the lazy collection could not be read afterwards.
     */
    @Query("select distinct p from WarehousePrintProfileJpaEntity p left join fetch p.printMethods where p.id in :ids")
    List<WarehousePrintProfileJpaEntity> findWithPrintMethods(@Param("ids") Collection<UUID> ids);

    /** Each of {@code methodIds} some warehouse prints, with how many do: {@code [UUID, Long]} rows. */
    @Query("""
            select m.printMethodId, count(p) from WarehousePrintProfileJpaEntity p join p.printMethods m
             where m.printMethodId in :methodIds group by m.printMethodId""")
    List<Object[]> countByPrintMethod(@Param("methodIds") Collection<UUID> methodIds);
}
