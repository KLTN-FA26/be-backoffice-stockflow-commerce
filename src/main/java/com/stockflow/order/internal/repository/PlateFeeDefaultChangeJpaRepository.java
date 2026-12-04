package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PlateFeeDefaultChangeJpaEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** The change log of the default plate fees, newest first over {@code ix_plate_fee_default_change_at}. */
public interface PlateFeeDefaultChangeJpaRepository extends JpaRepository<PlateFeeDefaultChangeJpaEntity, UUID> {

    Page<PlateFeeDefaultChangeJpaEntity> findAllByOrderByChangedAtDescIdDesc(Pageable page);
}
