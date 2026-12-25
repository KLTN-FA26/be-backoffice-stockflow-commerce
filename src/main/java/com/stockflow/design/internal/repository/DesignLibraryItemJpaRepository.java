package com.stockflow.design.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.entity.DesignLibraryItemJpaEntity;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Spring Data repository for {@link DesignLibraryItemJpaEntity}. */
public interface DesignLibraryItemJpaRepository extends BaseJpaRepository<DesignLibraryItemJpaEntity> {

    /**
     * The page's list; each filter left out is null.
     *
     * @param pattern a LIKE pattern, lower case and without diacritics, its own wildcards escaped by {@code \}; or null
     */
    @EntityGraph(attributePaths = "group")
    @Query("""
            select i from DesignLibraryItemJpaEntity i
             where i.kind = :kind
               and (:groupId is null or i.group.id = :groupId)
               and (:status is null or i.status = :status)
               and (:colourCount is null or i.colourCount = :colourCount)
               and (:pattern is null
                    or lower(function('public.unaccent', i.name)) like cast(:pattern as string) escape '\\')
            """)
    Page<DesignLibraryItemJpaEntity> search(@Param("kind") LibraryKind kind, @Param("groupId") UUID groupId,
                                            @Param("status") LibraryStatus status,
                                            @Param("colourCount") Integer colourCount,
                                            @Param("pattern") String pattern, Pageable page);

    /** What the studio shows, in its order: group, then the item's own order, then name. */
    @Query("""
            select i from DesignLibraryItemJpaEntity i join fetch i.group g
             where i.kind = :kind and i.status = com.stockflow.design.internal.domain.LibraryStatus.ACTIVE
             order by g.sortOrder, lower(g.name), g.id, i.sortOrder, lower(i.name)
            """)
    List<DesignLibraryItemJpaEntity> shown(@Param("kind") LibraryKind kind);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from DesignLibraryItemJpaEntity i where i.id = :id")
    Optional<DesignLibraryItemJpaEntity> lockById(@Param("id") UUID id);

    @Query("""
            select count(i) > 0 from DesignLibraryItemJpaEntity i
             where i.kind = :kind and lower(i.name) = lower(:name) and i.id <> :excludingId
            """)
    boolean nameTaken(@Param("kind") LibraryKind kind, @Param("name") String name,
                      @Param("excludingId") UUID excludingId);
}
