package com.stockflow.identity.internal.repository;

import com.stockflow.identity.internal.domain.PasswordResetLink;
import com.stockflow.identity.internal.domain.PasswordResetLinkRepository;
import com.stockflow.identity.internal.entity.PasswordResetLinkJpaEntity;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

/** Adapts {@link PasswordResetLinkRepository} onto {@link PasswordResetLinkJpaRepository}. */
@Repository
class PasswordResetLinkRepositoryAdapter implements PasswordResetLinkRepository {

    private final PasswordResetLinkJpaRepository links;

    PasswordResetLinkRepositoryAdapter(PasswordResetLinkJpaRepository links) {
        this.links = links;
    }

    @Override
    public Optional<PasswordResetLink> findOpenByUserId(UUID userId) {
        return links.findByUserIdAndConsumedAtIsNullAndRevokedAtIsNull(userId)
                .map(PasswordResetLinkRepositoryAdapter::toDomain);
    }

    @Override
    public PasswordResetLink save(PasswordResetLink link) {
        PasswordResetLinkJpaEntity row = links.findById(link.id()).orElseGet(() ->
                new PasswordResetLinkJpaEntity(link.id(), link.userId(), link.tokenDigest(), link.issuedAt(),
                        link.expiresAt()));
        row.apply(link.consumedAt(), link.revokedAt());
        return toDomain(links.saveAndFlush(row));
    }

    private static PasswordResetLink toDomain(PasswordResetLinkJpaEntity row) {
        return new PasswordResetLink(row.getId(), row.getUserId(), row.getTokenDigest(), row.getIssuedAt(),
                row.getExpiresAt(), row.getConsumedAt(), row.getRevokedAt(), row.getVersion());
    }
}
