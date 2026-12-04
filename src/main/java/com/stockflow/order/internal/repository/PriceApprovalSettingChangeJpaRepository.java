package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.PriceApprovalSettingChangeJpaEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** The change log of the price-approval threshold (Q6), newest first over {@code ix_price_approval_setting_change_at}. */
public interface PriceApprovalSettingChangeJpaRepository
        extends JpaRepository<PriceApprovalSettingChangeJpaEntity, UUID> {

    /** A page of changes, newest first; the time-ordered id breaks a tie of two changes in the same instant. */
    Page<PriceApprovalSettingChangeJpaEntity> findAllByOrderByChangedAtDescIdDesc(Pageable page);
}
