package com.stockflow.identity.internal.domain;

import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for {@link PasswordResetLink}. Callers serialise every change to one account's links by holding
 * that account's row lock ({@link UserRepository#findByIdForUpdate}) first; the partial unique index "one open link
 * per account" is the database's backstop.
 */
public interface PasswordResetLinkRepository {

    /** The account's open link (neither consumed nor revoked), expired or not. */
    Optional<PasswordResetLink> findOpenByUserId(UUID userId);

    /**
     * Writes the link and flushes, so a revocation reaches the database before its replacement is inserted -
     * Hibernate would otherwise order the INSERT first and trip the open-link index.
     */
    PasswordResetLink save(PasswordResetLink link);
}
