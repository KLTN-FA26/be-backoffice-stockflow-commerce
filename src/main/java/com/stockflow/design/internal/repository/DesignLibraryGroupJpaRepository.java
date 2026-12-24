package com.stockflow.design.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.entity.DesignLibraryGroupJpaEntity;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Spring Data repository for {@link DesignLibraryGroupJpaEntity}. */
public interface DesignLibraryGroupJpaRepository extends BaseJpaRepository<DesignLibraryGroupJpaEntity> {

    @Query("select g from DesignLibraryGroupJpaEntity g where g.kind = :kind order by g.sortOrder, lower(g.name)")
    List<DesignLibraryGroupJpaEntity> inOrder(@Param("kind") LibraryKind kind);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from DesignLibraryGroupJpaEntity g where g.id = :id")
    Optional<DesignLibraryGroupJpaEntity> lockById(@Param("id") UUID id);

    @Query("""
            select count(g) > 0 from DesignLibraryGroupJpaEntity g
             where g.kind = :kind and lower(g.name) = lower(:name) and g.id <> :excludingId
            """)
    boolean nameTaken(@Param("kind") LibraryKind kind, @Param("name") String name,
                      @Param("excludingId") UUID excludingId);

    /** Group id → how many items it holds, hidden ones included; a group with none is absent. */
    @Query("""
            select i.group.id, count(i) from DesignLibraryItemJpaEntity i where i.kind = :kind group by i.group.id
            """)
    List<Object[]> itemCounts(@Param("kind") LibraryKind kind);

    /** Group id → how many text templates it holds, hidden ones included; a group with none is absent. */
    @Query("select t.group.id, count(t) from DesignLibraryTextJpaEntity t group by t.group.id")
    List<Object[]> textCounts();
}
