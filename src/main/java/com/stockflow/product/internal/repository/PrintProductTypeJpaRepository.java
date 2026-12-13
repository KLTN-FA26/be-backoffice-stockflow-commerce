package com.stockflow.product.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.product.internal.entity.PrintProductTypeJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link PrintProductTypeJpaEntity}; the materials come eagerly with the type. */
public interface PrintProductTypeJpaRepository extends BaseJpaRepository<PrintProductTypeJpaEntity> {

    @Query("select t from PrintProductTypeJpaEntity t order by t.sortOrder, t.code")
    List<PrintProductTypeJpaEntity> findAllInOrder();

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
