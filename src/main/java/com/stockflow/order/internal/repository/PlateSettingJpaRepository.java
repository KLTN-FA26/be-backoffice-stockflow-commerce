package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PlateSettingJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

/** The one row of {@code ordering.plate_setting}. */
public interface PlateSettingJpaRepository extends JpaRepository<PlateSettingJpaEntity, Short> {

    @Query("select p from PlateSettingJpaEntity p where p.id = 1")
    Optional<PlateSettingJpaEntity> findSingle();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PlateSettingJpaEntity p where p.id = 1")
    Optional<PlateSettingJpaEntity> lockSingle();
}
