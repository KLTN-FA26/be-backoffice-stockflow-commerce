package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.DeliveryFailureFeeSuggestionJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/**
 * The redelivery fee suggestions of delivery failure cases (WF-05 redelivery spec §3.9). One statement over
 * {@code ix_delivery_failure_fee_suggestion_case}; the id breaks a tie of two rows computed in the same instant (ids are
 * time-ordered).
 */
public interface DeliveryFailureFeeSuggestionJpaRepository
        extends JpaRepository<DeliveryFailureFeeSuggestionJpaEntity, UUID> {

    /** The case's suggestions, newest first. */
    List<DeliveryFailureFeeSuggestionJpaEntity> findAllByCaseIdOrderByComputedAtDescIdDesc(UUID caseId);
}
