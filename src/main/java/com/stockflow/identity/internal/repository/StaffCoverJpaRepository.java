package com.stockflow.identity.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.identity.internal.entity.StaffCoverJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link StaffCoverJpaEntity}; reached through {@link StaffCoverRepositoryAdapter}. */
interface StaffCoverJpaRepository extends BaseJpaRepository<StaffCoverJpaEntity> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from StaffCoverJpaEntity c where c.id = :id")
    Optional<StaffCoverJpaEntity> lockById(@Param("id") UUID id);

    @Query("""
            select count(c) > 0 from StaffCoverJpaEntity c
            where c.userId = :userId and c.status = 'ACTIVE' and c.fromDate <= :to and c.toDate >= :from
            """)
    boolean overlapsActive(@Param("userId") UUID userId, @Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * Only covers whose stand-in is still a Sales agent - ACTIVE and holding one of {@code roleCodes}: a cover by someone
     * who cannot sign in, or who is no longer a salesperson, covers nothing (findings C2, C3), and who is responsible
     * falls through to the owner.
     */
    @Query("""
            select c from StaffCoverJpaEntity c
            where c.userId in :userIds and c.status = 'ACTIVE' and c.fromDate <= :day and c.toDate >= :day
              and exists (select 1 from UserJpaEntity u where u.id = c.coverUserId
                          and u.status = com.stockflow.identity.internal.domain.UserStatus.ACTIVE)
              and exists (select 1 from UserRoleJpaEntity ur, RoleJpaEntity r
                          where ur.userId = c.coverUserId and r.id = ur.roleId and r.code in :roleCodes)
            """)
    List<StaffCoverJpaEntity> findActiveOn(@Param("userIds") Collection<UUID> userIds, @Param("day") LocalDate day,
                                           @Param("roleCodes") Collection<String> roleCodes);

    /**
     * {@link #findActiveOn} read the other way: the absent people whose cover in force on {@code day} is
     * {@code coverUserId}, with the same conditions on the stand-in, so that the two can never disagree about a cover.
     */
    @Query("""
            select c.userId from StaffCoverJpaEntity c
            where c.coverUserId = :coverUserId and c.status = 'ACTIVE' and c.fromDate <= :day and c.toDate >= :day
              and exists (select 1 from UserJpaEntity u where u.id = c.coverUserId
                          and u.status = com.stockflow.identity.internal.domain.UserStatus.ACTIVE)
              and exists (select 1 from UserRoleJpaEntity ur, RoleJpaEntity r
                          where ur.userId = c.coverUserId and r.id = ur.roleId and r.code in :roleCodes)
            """)
    List<UUID> findCoveredOn(@Param("coverUserId") UUID coverUserId, @Param("day") LocalDate day,
                             @Param("roleCodes") Collection<String> roleCodes);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from StaffCoverJpaEntity c where c.coverUserId = :coverUserId and c.status = 'ACTIVE' order by c.id")
    List<StaffCoverJpaEntity> lockActiveStandingIn(@Param("coverUserId") UUID coverUserId);

    /**
     * Every cover, or one absent person's ({@code everyone} false), newest first; with {@code anyone} false only those in
     * which {@code viewer} is the absent person or the stand-in (finding S3).
     */
    @Query("""
            select c from StaffCoverJpaEntity c
            where (:everyone = true or c.userId = :userId)
              and (:anyone = true or c.userId = :viewer or c.coverUserId = :viewer)
            order by c.fromDate desc, c.id desc
            """)
    List<StaffCoverJpaEntity> list(@Param("everyone") boolean everyone, @Param("userId") UUID userId,
                                   @Param("anyone") boolean anyone, @Param("viewer") UUID viewer, Pageable page);

    /** {@link #list} of the covers not cancelled that end on {@code activeOn} or later. */
    @Query("""
            select c from StaffCoverJpaEntity c
            where (:everyone = true or c.userId = :userId) and c.status = 'ACTIVE' and c.toDate >= :activeOn
              and (:anyone = true or c.userId = :viewer or c.coverUserId = :viewer)
            order by c.fromDate desc, c.id desc
            """)
    List<StaffCoverJpaEntity> listActive(@Param("everyone") boolean everyone, @Param("userId") UUID userId,
                                         @Param("anyone") boolean anyone, @Param("viewer") UUID viewer,
                                         @Param("activeOn") LocalDate activeOn, Pageable page);
}
