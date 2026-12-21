package com.stockflow.customer.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.customer.internal.domain.CustomerRepository;
import com.stockflow.customer.internal.domain.CustomerStatus;
import com.stockflow.identity.api.CustomerPasswordResets;
import com.stockflow.identity.api.PasswordResetLinkIssued;
import com.stockflow.notification.api.NotificationService;
import com.stockflow.notification.api.PasswordResetMail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.util.Optional;
import java.util.UUID;

/**
 * "Forgot password" on the storefront: a customer asks for a reset link by e-mail and sets a new password from it.
 *
 * <p>The link is identity's ({@link CustomerPasswordResets}); this class adds what identity cannot: the customer's
 * own state (a customer that is not ACTIVE - blocked, closed, still pending - gets nothing, even if its account were
 * somehow usable) and the e-mail, which must follow the commit and which identity cannot send (notification depends on
 * identity). The request answers the same whatever happened: the controller returns before anything about the account
 * is known to the caller, and the mail goes out on another thread so the time taken says little more than the body.</p>
 *
 * <p>The mail has its own switch, ON by default ({@code stockflow.customer.password-reset.mail-enabled}): the
 * customer order mail switch is off by default and must not silence this - a reset link nobody receives is a locked
 * out customer.</p>
 */
@Service
public class PortalPasswordResetService {

    private static final Logger log = LoggerFactory.getLogger(PortalPasswordResetService.class);

    private final CustomerRepository customers;
    private final CustomerPasswordResets resets;
    private final NotificationService notifications;
    private final TransactionTemplate transactions;
    private final TaskExecutor mailExecutor;
    private final String resetUrl;
    private final boolean mailEnabled;

    PortalPasswordResetService(CustomerRepository customers, CustomerPasswordResets resets,
                               NotificationService notifications, PlatformTransactionManager transactionManager,
                               @Qualifier("applicationTaskExecutor") TaskExecutor mailExecutor,
                               @Value("${stockflow.customer.password-reset-url:}") String resetUrl,
                               @Value("${stockflow.customer.password-reset.mail-enabled:true}") boolean mailEnabled) {
        this.customers = customers;
        this.resets = resets;
        this.notifications = notifications;
        this.transactions = new TransactionTemplate(transactionManager);
        this.mailExecutor = mailExecutor;
        this.resetUrl = validated(resetUrl);
        this.mailEnabled = mailEnabled;
    }

    /**
     * Sends a reset link to {@code email} if it signs in to an ACTIVE customer's account; otherwise does nothing.
     * Either way the caller learns nothing.
     *
     * @throws BusinessException {@code PASSWORD_RESET_UNAVAILABLE} when no reset address is configured - for every
     *         address alike, so it tells nothing about any account
     */
    public void request(String email) {
        requireConfigured();
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("A reset request runs its own transaction; call it outside one");
        }
        Optional<Issued> issued = transactions.execute(status -> resets.issue(email)
                .flatMap(link -> customers.findByUserId(link.userId())
                        .filter(customer -> customer.status() == CustomerStatus.ACTIVE)
                        .map(customer -> new Issued(link, customer.fullName()))
                        .or(() -> {
                            // Not a customer we serve: undo the link rather than leave a live one unsent.
                            status.setRollbackOnly();
                            return Optional.empty();
                        })));
        issued.ifPresent(this::deliver);
    }

    /**
     * Sets the new password from a reset link.
     *
     * @throws BusinessException {@code PASSWORD_RESET_INVALID}; {@code VALIDATION_FAILED} for a weak password
     */
    public UUID reset(String token, String newPassword) {
        return resets.reset(token, newPassword);
    }

    private record Issued(PasswordResetLinkIssued link, String companyName) {
    }

    /** After the commit, off the request thread. Logs who and when, never the link; a failure is logged only. */
    private void deliver(Issued issued) {
        PasswordResetLinkIssued link = issued.link();
        if (!mailEnabled) {
            log.info("Password reset link {} for account {} not e-mailed: the mail is switched off", link.linkId(),
                    link.userId());
            return;
        }
        String contact = link.fullName() != null ? link.fullName() : issued.companyName();
        PasswordResetMail mail = new PasswordResetMail(link.email(), contact, resetUrl + "#token=" + link.token(),
                link.expiresAt());
        mailExecutor.execute(() -> {
            try {
                notifications.sendPasswordReset(mail);
                log.info("Password reset link {} e-mailed to account {} (expires {})", link.linkId(), link.userId(),
                        link.expiresAt());
            } catch (RuntimeException failed) {
                log.warn("Password reset link {} e-mail to account {} failed: {}", link.linkId(), link.userId(),
                        failed.getClass().getSimpleName());
            }
        });
    }

    private void requireConfigured() {
        if (resetUrl == null) {
            throw new BusinessException(ErrorCode.PASSWORD_RESET_UNAVAILABLE,
                    "stockflow.customer.password-reset-url is not configured");
        }
    }

    /**
     * Blank leaves reset switched off (503) rather than failing startup. A present value must be an absolute http(s)
     * address without a fragment: the token is appended as one, which browsers never send to a server or put in a
     * Referer header.
     */
    private static String validated(String url) {
        if (url == null || url.isBlank()) return null;
        URI uri = URI.create(url.trim());
        if (!uri.isAbsolute() || uri.getFragment() != null
                || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) {
            throw new IllegalArgumentException(
                    "stockflow.customer.password-reset-url must be an absolute http(s) URL without a fragment");
        }
        return uri.toString();
    }
}
