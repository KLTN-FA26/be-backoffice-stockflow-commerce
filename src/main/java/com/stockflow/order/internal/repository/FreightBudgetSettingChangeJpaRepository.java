package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.FreightBudgetSettingChangeJpaEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** The change log of the vehicle budget parameters (VC-14), newest first over {@code ix_freight_budget_setting_change_at}. */
public interface FreightBudgetSettingChangeJpaRepository
        extends JpaRepository<FreightBudgetSettingChangeJpaEntity, UUID> {

    /** A page of changes, newest first; the time-ordered id breaks a tie of two changes in the same instant. */
    Page<FreightBudgetSettingChangeJpaEntity> findAllByOrderByChangedAtDescIdDesc(Pageable page);
}
