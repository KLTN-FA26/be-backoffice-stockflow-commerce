package com.stockflow.fulfillment.internal.repository;

import com.stockflow.fulfillment.internal.entity.ConsolidationSettingChangeJpaEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** The change log of the consolidation switch (VC-13), newest first over {@code ix_consolidation_setting_change_at}. */
public interface ConsolidationSettingChangeJpaRepository
        extends JpaRepository<ConsolidationSettingChangeJpaEntity, UUID> {

    /** A page of switches, newest first; the time-ordered id breaks a tie of two in the same instant. */
    Page<ConsolidationSettingChangeJpaEntity> findAllByOrderByChangedAtDescIdDesc(Pageable page);
}
