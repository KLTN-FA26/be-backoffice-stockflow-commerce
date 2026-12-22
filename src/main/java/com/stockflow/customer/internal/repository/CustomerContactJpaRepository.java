package com.stockflow.customer.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.customer.internal.entity.CustomerContactJpaEntity;

import java.util.List;
import java.util.UUID;

/** Spring Data repository for {@link CustomerContactJpaEntity}. */
interface CustomerContactJpaRepository extends BaseJpaRepository<CustomerContactJpaEntity> {

    List<CustomerContactJpaEntity> findByCustomerId(UUID customerId);
}
