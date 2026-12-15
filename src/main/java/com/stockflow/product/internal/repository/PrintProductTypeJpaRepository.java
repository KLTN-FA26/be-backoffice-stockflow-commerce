package com.stockflow.product.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.product.internal.entity.PrintProductTypeJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link PrintProductTypeJpaEntity}; the materials come eagerly with the type. */
public interface PrintProductTypeJpaRepository extends BaseJpaRepository<PrintProductTypeJpaEntity> {

    /**
     * Every type with its materials in one statement: the eager collection would otherwise be read with one more
     * statement per type.
     */
    @Query("select distinct t from PrintProductTypeJpaEntity t left join fetch t.materials order by t.sortOrder, t.code")
    List<PrintProductTypeJpaEntity> findAllInOrder();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from PrintProductTypeJpaEntity t where t.id = :id")
    Optional<PrintProductTypeJpaEntity> lockById(@Param("id") UUID id);

    boolean existsByCode(String code);

    @Query("""
            select count(t) > 0 from PrintProductTypeJpaEntity t
             where lower(t.name) = lower(:name) and t.id <> :excludingId
            """)
    boolean nameTaken(@Param("name") String name, @Param("excludingId") UUID excludingId);

    /** Over {@code uk_print_product_type_materials_active}, the automatic match's own index. */
    @Query(value = """
            select t.code from product.print_product_type_materials m
              join product.print_product_types t on t.id = m.print_product_type_id
             where m.shape = :shape and m.material = :material and m.type_status = 'ACTIVE'
               and t.id <> :excludingId
            """, nativeQuery = true)
    Optional<String> activeTypeTaking(@Param("shape") String shape, @Param("material") String material,
                                      @Param("excludingId") UUID excludingId);
}
