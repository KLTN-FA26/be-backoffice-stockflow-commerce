package com.stockflow.design.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.entity.DesignLibraryTextJpaEntity;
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

/** Spring Data repository for {@link DesignLibraryTextJpaEntity}. */
public interface DesignLibraryTextJpaRepository extends BaseJpaRepository<DesignLibraryTextJpaEntity> {

    /**
     * The page's list; each filter left out is null.
     *
     * @param pattern a LIKE pattern, lower case and without diacritics, its own wildcards escaped by {@code \}; or null
     */
    @EntityGraph(attributePaths = "group")
    @Query("""
            select t from DesignLibraryTextJpaEntity t
             where (:groupId is null or t.group.id = :groupId)
               and (:status is null or t.status = :status)
               and (:colourCount is null or t.colourCount = :colourCount)
               and (:fontCode is null or array_contains(t.fontCodes, cast(:fontCode as string)))
               and (:pattern is null
                    or lower(function('public.unaccent', t.name)) like cast(:pattern as string) escape '\\')
            """)
    Page<DesignLibraryTextJpaEntity> search(@Param("groupId") UUID groupId, @Param("status") LibraryStatus status,
                                            @Param("colourCount") Integer colourCount,
                                            @Param("fontCode") String fontCode, @Param("pattern") String pattern,
                                            Pageable page);

    /** What the studio shows, in its order: group, then the template's own order, then name. */
    @Query("""
            select t from DesignLibraryTextJpaEntity t join fetch t.group g
             where t.status = com.stockflow.design.internal.domain.LibraryStatus.ACTIVE
             order by g.sortOrder, lower(g.name), g.id, t.sortOrder, lower(t.name)
            """)
    List<DesignLibraryTextJpaEntity> shown();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from DesignLibraryTextJpaEntity t where t.id = :id")
    Optional<DesignLibraryTextJpaEntity> lockById(@Param("id") UUID id);

    @Query("""
            select count(t) > 0 from DesignLibraryTextJpaEntity t
             where lower(t.name) = lower(:name) and t.id <> :excludingId
            """)
    boolean nameTaken(@Param("name") String name, @Param("excludingId") UUID excludingId);
}
