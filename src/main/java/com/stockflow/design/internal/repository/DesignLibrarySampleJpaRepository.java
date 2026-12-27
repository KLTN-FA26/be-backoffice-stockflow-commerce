package com.stockflow.design.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.design.internal.domain.LibrarySample;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.entity.DesignLibrarySampleJpaEntity;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Spring Data repository for {@link DesignLibrarySampleJpaEntity}. */
public interface DesignLibrarySampleJpaRepository extends BaseJpaRepository<DesignLibrarySampleJpaEntity> {

    /**
     * The page's list; each filter left out is null.
     *
     * @param family  a {@code LibrarySample.Family} by name: the samples offered for that kind of product
     * @param pattern a LIKE pattern, lower case and without diacritics, its own wildcards escaped by {@code \}; or null
     */
    @Query("""
            select s from DesignLibrarySampleJpaEntity s
             where (:status is null or s.status = :status)
               and (:layout is null or s.layout = :layout)
               and (cast(:family as string) is null
                    or (cast(:family as string) = 'CUP' and s.cupPlace is not null)
                    or (cast(:family as string) = 'BOWL' and s.bowlPlace is not null)
                    or (cast(:family as string) = 'BOX' and s.boxPlace is not null)
                    or (cast(:family as string) = 'BAG' and s.bagPlace is not null))
               and (:pattern is null
                    or lower(function('public.unaccent', s.name)) like cast(:pattern as string) escape '\\')
            """)
    Page<DesignLibrarySampleJpaEntity> search(@Param("status") LibraryStatus status,
                                              @Param("layout") LibrarySample.Layout layout,
                                              @Param("family") String family, @Param("pattern") String pattern,
                                              Pageable page);

    /** What the studio offers; it puts them in the order of the product it is for. */
    @Query("""
            select s from DesignLibrarySampleJpaEntity s
             where s.status = com.stockflow.design.internal.domain.LibraryStatus.ACTIVE
             order by lower(s.name)
            """)
    List<DesignLibrarySampleJpaEntity> shown();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from DesignLibrarySampleJpaEntity s where s.id = :id")
    Optional<DesignLibrarySampleJpaEntity> lockById(@Param("id") UUID id);

    @Query("""
            select count(s) > 0 from DesignLibrarySampleJpaEntity s
             where lower(s.name) = lower(:name) and s.id <> :excludingId
            """)
    boolean nameTaken(@Param("name") String name, @Param("excludingId") UUID excludingId);
}
