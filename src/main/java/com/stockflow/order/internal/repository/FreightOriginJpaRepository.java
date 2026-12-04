package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.entity.FreightOriginJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** The point each warehouse's trucks leave from (pricing plan 2026-12-03 section 2.2), by warehouse id. */
public interface FreightOriginJpaRepository extends JpaRepository<FreightOriginJpaEntity, UUID> {
}
