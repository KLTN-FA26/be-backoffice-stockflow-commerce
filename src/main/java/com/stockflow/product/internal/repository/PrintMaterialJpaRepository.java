package com.stockflow.product.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.product.internal.entity.PrintMaterialJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link PrintMaterialJpaEntity}. */
public interface PrintMaterialJpaRepository extends BaseJpaRepository<PrintMaterialJpaEntity> {

    @Query("select m from PrintMaterialJpaEntity m order by m.sortOrder, m.code")
    List<PrintMaterialJpaEntity> findAllInOrder();

    Optional<PrintMaterialJpaEntity> findByCode(String code);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from PrintMaterialJpaEntity m where m.id = :id")
    Optional<PrintMaterialJpaEntity> lockById(@Param("id") UUID id);

    boolean existsByCode(String code);

    @Query("""
            select count(m) > 0 from PrintMaterialJpaEntity m
             where lower(m.name) = lower(:name) and m.id <> :excludingId
            """)
    boolean nameTaken(@Param("name") String name, @Param("excludingId") UUID excludingId);

    /**
     * How many templates' models are made of each material ({@code model_params_json->>'material'}): what a change of
     * base reaches.
     */
    @Query(value = """
            select t.model_params_json ->> 'material' as material, count(*) as templates
              from product.customization_templates t
             where t.model_params_json ->> 'material' is not null
             group by 1
            """, nativeQuery = true)
    List<Object[]> templateCounts();
}
