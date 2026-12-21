package com.stockflow.identity.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Roles;
import com.stockflow.contracts.CredentialsReset;
import com.stockflow.contracts.SignInSessionsEnded;
import com.stockflow.identity.api.CustomerPasswordResets;
import com.stockflow.identity.api.PasswordResetLinkIssued;
import com.stockflow.identity.internal.domain.AccountLinkToken;
import com.stockflow.identity.internal.domain.PasswordPolicy;
import com.stockflow.identity.internal.domain.PasswordResetLink;
import com.stockflow.identity.internal.domain.PasswordResetLinkRepository;
import com.stockflow.identity.internal.domain.SessionEndReason;
import com.stockflow.identity.internal.domain.User;
import com.stockflow.identity.internal.domain.UserId;
import com.stockflow.identity.internal.domain.UserRepository;
import com.stockflow.identity.internal.domain.UserStatus;
import com.stockflow.identity.internal.repository.RoleJpaRepository;
import com.stockflow.identity.internal.repository.UserRoleJpaRepository;
import com.stockflow.identity.internal.repository.UserSessionJpaRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Storefront customers reset a forgotten password from an e-mailed link.
 *
 * <p>Every change to one account's links first takes that account's row lock, so two requests, or a request and a
 * reset, are serialised and one sees the other's result. The audit records each issue and each reset against the
 * account (never the token, never the address typed); a request that issues nothing leaves an entry with no subject,
 * which is how a run of requests from one source shows up for whoever investigates.</p>
 */
@Service
@Transactional
class CustomerPasswordResetService implements CustomerPasswordResets {

    private final UserRepository users;
    private final PasswordResetLinkRepository links;
    private final UserRoleJpaRepository userRoles;
    private final RoleJpaRepository roles;
    private final UserSessionJpaRepository sessions;
    private final PasswordEncoder passwordEncoder;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final Duration lifetime;
    private final Duration cooldown;

    CustomerPasswordResetService(UserRepository users, PasswordResetLinkRepository links,
                                 UserRoleJpaRepository userRoles, RoleJpaRepository roles,
                                 UserSessionJpaRepository sessions, PasswordEncoder passwordEncoder,
                                 ApplicationEventPublisher events, Clock clock,
                                 @Value("${stockflow.identity.password-reset.lifetime:PT30M}") Duration lifetime,
                                 @Value("${stockflow.identity.password-reset.cooldown:PT1M}") Duration cooldown) {
        if (lifetime.compareTo(Duration.ofMinutes(1)) < 0 || lifetime.compareTo(PasswordResetLink.MAX_LIFETIME) > 0) {
            throw new IllegalArgumentException("stockflow.identity.password-reset.lifetime must be between 1 minute and 1 day");
        }
        if (cooldown.isNegative() || cooldown.compareTo(lifetime) >= 0) {
            throw new IllegalArgumentException("stockflow.identity.password-reset.cooldown must be shorter than the lifetime");
        }
        this.users = users;
        this.links = links;
        this.userRoles = userRoles;
        this.roles = roles;
        this.sessions = sessions;
        this.passwordEncoder = passwordEncoder;
        this.events = events;
        this.clock = clock;
        this.lifetime = lifetime;
        this.cooldown = cooldown;
    }

    @Override
    @Auditable(action = AuditAction.CREATE, resourceType = "password-reset-link",
            resourceId = "#result?.orElse(null)?.userId()")
    public Optional<PasswordResetLinkIssued> issue(String email) {
        if (email == null || email.isBlank()) return Optional.empty();
        String address = email.trim().toLowerCase(Locale.ROOT);
        Optional<UUID> found = users.findByEmail(address).map(user -> user.id().value());
        if (found.isEmpty()) return Optional.empty();
        // Judged again under the lock: a block or a role change racing this request wins or loses whole.
        User user = users.findByIdForUpdate(new UserId(found.get())).orElse(null);
        if (user == null || !eligible(user)) return Optional.empty();
        Instant now = clock.instant();
        Optional<PasswordResetLink> open = links.findOpenByUserId(user.id().value());
        if (open.filter(link -> link.coolingDown(now, cooldown)).isPresent()) return Optional.empty();
        open.ifPresent(link -> {
            link.revoke(now);
            links.save(link);
        });
        AccountLinkToken token = AccountLinkToken.generate(user.id().value());
        PasswordResetLink link = links.save(PasswordResetLink.issue(Identifiers.newId(), token, now, lifetime));
        return Optional.of(new PasswordResetLinkIssued(link.id(), user.id().value(), user.email(), user.fullName(),
                token.value(), link.expiresAt()));
    }

    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "user-password-reset", resourceId = "#result")
    public UUID reset(String token, String newPassword) {
        AccountLinkToken parsed = AccountLinkToken.parse(token)
                .orElseThrow(() -> new BusinessException(ErrorCode.PASSWORD_RESET_INVALID));
        User user = users.findByIdForUpdate(new UserId(parsed.userId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.PASSWORD_RESET_INVALID));
        Instant now = clock.instant();
        // The link first, then the account, then the password: a weak password never tells anyone a link is live,
        // and it is refused without consuming the link so the customer can try again.
        PasswordResetLink link = links.findOpenByUserId(parsed.userId())
                .filter(open -> open.redeemableBy(parsed, now))
                .orElseThrow(() -> new BusinessException(ErrorCode.PASSWORD_RESET_INVALID));
        if (!eligible(user)) throw new BusinessException(ErrorCode.PASSWORD_RESET_INVALID);
        PasswordPolicy.violation(newPassword).ifPresent(reason -> {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, reason);
        });
        link.consume(parsed, now);
        user.resetOwnPassword(passwordEncoder.encode(newPassword));
        links.save(link);
        users.save(user);
        UUID userId = user.id().value();
        // As an administrator's reset: every session ends, and the credentials held elsewhere end with the event.
        if (sessions.revokeLive(userId, null, now, SessionEndReason.PASSWORD_RESET) > 0) {
            events.publishEvent(new SignInSessionsEnded(userId, now));
        }
        events.publishEvent(new CredentialsReset(userId, CredentialsReset.Cause.SELF_SERVICE_RESET, now));
        return userId;
    }

    /** ACTIVE, with a password, holding CUSTOMER and nothing else. */
    private boolean eligible(User user) {
        if (user.status() != UserStatus.ACTIVE || user.awaitingActivation()) return false;
        var held = userRoles.findByUserId(user.id().value());
        if (held.isEmpty()) return false;
        UUID customerRole = roles.findByCode(Roles.CUSTOMER).orElseThrow(() ->
                new IllegalStateException("The CUSTOMER role is seeded by migration and must exist")).getId();
        return held.stream().allMatch(row -> row.getRoleId().equals(customerRole));
    }
}
