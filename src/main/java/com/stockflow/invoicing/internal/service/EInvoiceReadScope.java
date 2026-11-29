package com.stockflow.invoicing.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.SalesOwnership;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.invoicing.internal.domain.EInvoiceQueries;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Which e-invoices a back-office reader may see (role screens C-I; QUYET-DINH B5, F5). Sales read invoices since
 * V20270130000100, but only those of the customers they act for - the customers they own, those of a colleague they
 * stand in for today, and those nobody works for (BR-S12, the rule quotes and contracts follow): an invoice carries the
 * buyer's tax code, address and amounts, which another salesperson's customer has not shared with them. A holder of
 * {@value #ALL_CUSTOMERS}{@code :READ} - the accountant, the Sales Manager, the administrator - reads every customer's.
 *
 * <p>An invoice the reader may not see is answered {@code EINVOICE_NOT_FOUND} (404), exactly as an id that names no
 * invoice: a 403 would confirm that the id is an invoice of someone else's customer. The check runs before anything
 * else of the invoice is read, so no other refusal (not issued, no agreement) can tell the two apart either.</p>
 *
 * <p>Asked on every request and never cached (QUYET-DINH A5): a salesperson whose customer was given to someone else, or
 * whose cover ended, loses its invoices on the next request.</p>
 */
@Service
@Transactional(readOnly = true)
public class EInvoiceReadScope {

    /**
     * The resource whose READ opens every customer's invoices and the register, declared by
     * {@code EInvoicesAllCustomersResourceDeclaration} as {@code InvoicingResources.EINVOICES_ALL_CUSTOMERS}. Spelled
     * here because the service layer does not reach into the controllers; {@code EInvoiceReadScopeCodeTest} keeps the
     * two equal.
     */
    public static final String ALL_CUSTOMERS = "einvoices-all-customers";

    /**
     * The customers whose invoices a list may show.
     *
     * @param all every customer's; {@code ids} is then empty and not to be used
     * @param ids exactly these customers' when not {@code all} - possibly none, which lists nothing
     */
    public record Customers(boolean all, Set<UUID> ids) {

        static final Customers EVERY = new Customers(true, Set.of());

        public Customers {
            ids = ids == null ? Set.of() : Set.copyOf(ids);
        }

        static Customers only(Set<UUID> ids) {
            return new Customers(false, ids);
        }

        /** Nothing to list: the caller answers an empty page without asking the database. */
        public boolean none() {
            return !all && ids.isEmpty();
        }

        /** The ids to hold a query to; null for every customer. */
        public Set<UUID> restriction() {
            return all ? null : ids;
        }
    }

    private final EInvoiceQueries queries;
    private final SalesOwnership ownership;
    private final SalesReach reach;
    private final IdentityService identities;
    private final Clock clock;

    EInvoiceReadScope(EInvoiceQueries queries, SalesOwnership ownership, SalesReach reach, IdentityService identities,
                      Clock clock) {
        this.queries = queries;
        this.ownership = ownership;
        this.reach = reach;
        this.identities = identities;
        this.clock = clock;
    }

    /** Whether {@code user} reads every customer's invoices. False for nobody. */
    public boolean readsEveryCustomer(CurrentUser user) {
        return user != null && user.can(ALL_CUSTOMERS, Action.READ);
    }

    /**
     * Refuses an invoice {@code user} may not read, as if it did not exist; does nothing otherwise. For a reader of
     * every customer's invoices it reads nothing, and a missing invoice is left to the read that follows, which answers
     * the same 404.
     *
     * @throws BusinessException {@code EINVOICE_NOT_FOUND} for no such invoice, and for one of a customer the reader
     *         does not act for
     */
    public void requireReadable(CurrentUser user, UUID einvoiceId) {
        if (readsEveryCustomer(user)) {
            return;
        }
        UUID customer = queries.customerOf(einvoiceId).orElse(null);
        if (user == null || customer == null || !ownership.mayActFor(user.userId(), customer, today())) {
            throw new BusinessException(ErrorCode.EINVOICE_NOT_FOUND);
        }
    }

    /**
     * Of {@code userIds}, those who may read the invoice today - by {@link #requireReadable}'s rule, for staff who are
     * not the caller of a request: a notice about the invoice goes to its readers only (review question 6), or it would
     * name an invoice of another salesperson's customer to someone who gets 404 opening it. The holders of
     * {@value #ALL_CUSTOMERS}{@code :READ} in one read, then {@code mayActFor} for each of the others - bounded by the
     * staff the caller asks about. None for an invoice that does not exist.
     */
    public Set<UUID> readersAmong(UUID einvoiceId, Collection<UUID> userIds) {
        Set<UUID> asked = new LinkedHashSet<>(userIds);
        asked.remove(null);
        if (asked.isEmpty()) {
            return Set.of();
        }
        Set<UUID> everyCustomer = new HashSet<>(identities.notificationRecipientsHolding(
                ALL_CUSTOMERS + ":" + Action.READ.name(), null).stream().map(StaffContact::userId)
                .filter(Objects::nonNull).toList());
        UUID customer = queries.customerOf(einvoiceId).orElse(null);
        if (customer == null) {
            return Set.of();
        }
        LocalDate today = today();
        Set<UUID> readers = new LinkedHashSet<>();
        for (UUID user : asked) {
            if (everyCustomer.contains(user) || ownership.mayActFor(user, customer, today)) {
                readers.add(user);
            }
        }
        return Set.copyOf(readers);
    }

    /**
     * The customers whose invoices a list shows {@code user}.
     *
     * @param responsibleToMe only the customers the reader answers for today - owned or covered (QUYET-DINH B4) - for
     *                        every reader alike: the accountant, or a manager who owns or covers no customer, answers
     *                        for none in particular, so it is none for them
     */
    public Customers listable(CurrentUser user, boolean responsibleToMe) {
        if (user == null) {
            return Customers.only(Set.of());
        }
        if (!responsibleToMe && readsEveryCustomer(user)) {
            return Customers.EVERY;
        }
        SalesReach.Reach acting = reach.reachOf(user.userId(), today());
        if (responsibleToMe) {
            return Customers.only(acting.responsible());
        }
        return acting.everyCustomer() ? Customers.EVERY : Customers.only(acting.actingFor());
    }

    private LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }
}
