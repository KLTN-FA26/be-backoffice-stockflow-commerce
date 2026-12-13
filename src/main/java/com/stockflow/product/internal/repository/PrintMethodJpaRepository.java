package com.stockflow.product.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.product.internal.entity.PrintMethodJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link PrintMethodJpaEntity}; a method is always read with its cells, in one statement. */
public interface PrintMethodJpaRepository extends BaseJpaRepository<PrintMethodJpaEntity> {

    @Query("select distinct m from PrintMethodJpaEntity m left join fetch m.cells where m.id = :id")
    Optional<PrintMethodJpaEntity> findWithCellsById(@Param("id") UUID id);

    @Query("select distinct m from PrintMethodJpaEntity m left join fetch m.cells where m.code = :code")
    Optional<PrintMethodJpaEntity> findWithCellsByCode(@Param("code") String code);

    @Query("select distinct m from PrintMethodJpaEntity m left join fetch m.cells order by m.sortOrder, m.code")
    List<PrintMethodJpaEntity> findAllWithCells();

    /**
     * The method's row alone, {@code FOR UPDATE}: PostgreSQL refuses {@code FOR UPDATE} on the nullable side of the
     * cells' outer join, so the lock is taken first and the cells are fetched after it, in the same persistence
     * context.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from PrintMethodJpaEntity m where m.id = :id")
    Optional<PrintMethodJpaEntity> lockById(@Param("id") UUID id);

    boolean existsByCode(String code);

    @Query("""
            select count(m) > 0 from PrintMethodJpaEntity m
             where lower(m.name) = lower(:name) and m.id <> :excludingId
            """)
    boolean nameTaken(@Param("name") String name, @Param("excludingId") UUID excludingId);
}
