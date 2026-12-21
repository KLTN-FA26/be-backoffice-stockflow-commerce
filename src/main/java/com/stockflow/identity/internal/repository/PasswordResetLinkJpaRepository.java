package com.stockflow.identity.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.identity.internal.entity.PasswordResetLinkJpaEntity;

import java.util.Optional;
import java.util.UUID;

/** Spring Data repository for {@link PasswordResetLinkJpaEntity}. */
interface PasswordResetLinkJpaRepository extends BaseJpaRepository<PasswordResetLinkJpaEntity> {

    Optional<PasswordResetLinkJpaEntity> findByUserIdAndConsumedAtIsNullAndRevokedAtIsNull(UUID userId);
}
