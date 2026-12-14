package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.ProducerJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface ProducerJpaRepository extends BaseJpaRepository<ProducerJpaEntity> {

    boolean existsByCode(String code);

    /**
     * The producer with its print methods in one statement: a production order is sent outside a transaction, where
     * the lazy collection could not be read afterwards.
     */
    @Query("select p from ProducerJpaEntity p left join fetch p.printMethods where p.id = :id")
    Optional<ProducerJpaEntity> findWithPrintMethodsById(@Param("id") UUID id);

    /** Each of {@code methodIds} some producer declares, with how many do: {@code [UUID, Long]} rows. */
    @Query("""
            select m.printMethodId, count(p) from ProducerJpaEntity p join p.printMethods m
             where m.printMethodId in :methodIds group by m.printMethodId""")
    List<Object[]> countByPrintMethod(@Param("methodIds") Collection<UUID> methodIds);
}
