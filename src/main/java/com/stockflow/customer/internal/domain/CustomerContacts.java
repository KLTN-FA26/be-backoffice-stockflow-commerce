package com.stockflow.customer.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One customer's contacts as a whole, so the rules across them live in one place: the first contact is the primary,
 * there is exactly one primary while any contact exists, the primary is not removed while others remain (another is
 * made primary first, a choice nobody but Sales can make), and a company has at most {@value #LIMIT} contacts.
 * {@code uk_customer_contact_primary} and the deferred {@code tg_customer_contact_one_primary} say the same in the
 * database. Callers hold the customer's row lock, so two screens changing one customer's contacts take turns.
 *
 * <p>Each change returns the contacts to write; the unchanged ones are not among them.</p>
 */
public final class CustomerContacts {

    public static final int LIMIT = 20;

    private final UUID customerId;
    private final List<CustomerContact> contacts;

    public CustomerContacts(UUID customerId, List<CustomerContact> contacts) {
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.contacts = new ArrayList<>(contacts);
    }

    /** Primary first, then by name: the order every screen shows. */
    public List<CustomerContact> listed() {
        return contacts.stream()
                .sorted(Comparator.comparing((CustomerContact c) -> !c.primary())
                        .thenComparing(c -> c.fullName().toLowerCase(java.util.Locale.ROOT))
                        .thenComparing(CustomerContact::id))
                .toList();
    }

    /**
     * Adds a contact; the first one, or one marked primary, becomes the primary.
     *
     * @throws BusinessException {@code CUSTOMER_CONTACT_LIMIT_REACHED}
     */
    public List<CustomerContact> add(CustomerContact added) {
        requireOwn(added);
        if (contacts.size() >= LIMIT) throw new BusinessException(ErrorCode.CUSTOMER_CONTACT_LIMIT_REACHED);
        boolean primary = contacts.isEmpty() || added.primary();
        List<CustomerContact> changed = primary ? demoteCurrent() : new ArrayList<>();
        CustomerContact stored = added.withPrimary(primary);
        contacts.add(stored);
        changed.add(stored);
        return changed;
    }

    /**
     * Replaces a contact's details. Marking it primary moves the mark; unmarking the primary is refused - the mark
     * moves only by giving it to another.
     *
     * @throws BusinessException {@code CUSTOMER_CONTACT_NOT_FOUND}; {@code OPTIMISTIC_LOCK} for a stale version;
     *         {@code CUSTOMER_CONTACT_PRIMARY_REQUIRED}
     */
    public List<CustomerContact> update(CustomerContact replacement, long expectedVersion) {
        requireOwn(replacement);
        CustomerContact current = find(replacement.id());
        if (current.version() != expectedVersion) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "The contact was changed by someone else");
        }
        if (current.primary() && !replacement.primary()) {
            throw new BusinessException(ErrorCode.CUSTOMER_CONTACT_PRIMARY_REQUIRED,
                    "Make another contact primary instead");
        }
        List<CustomerContact> changed = replacement.primary() && !current.primary() ? demoteCurrent()
                : new ArrayList<>();
        contacts.replaceAll(c -> c.id().equals(current.id()) ? replacement : c);
        changed.add(replacement);
        return changed;
    }

    /** @throws BusinessException {@code CUSTOMER_CONTACT_NOT_FOUND} */
    public List<CustomerContact> makePrimary(UUID contactId) {
        CustomerContact chosen = find(contactId);
        if (chosen.primary()) return List.of();
        List<CustomerContact> changed = demoteCurrent();
        CustomerContact promoted = chosen.withPrimary(true);
        contacts.replaceAll(c -> c.id().equals(contactId) ? promoted : c);
        changed.add(promoted);
        return changed;
    }

    /**
     * Removes a contact. The primary goes only when it is the last one.
     *
     * @throws BusinessException {@code CUSTOMER_CONTACT_NOT_FOUND}; {@code CUSTOMER_CONTACT_PRIMARY_REQUIRED}
     */
    public CustomerContact remove(UUID contactId) {
        CustomerContact removed = find(contactId);
        if (removed.primary() && contacts.size() > 1) {
            throw new BusinessException(ErrorCode.CUSTOMER_CONTACT_PRIMARY_REQUIRED,
                    "Make another contact primary before removing this one");
        }
        contacts.remove(removed);
        return removed;
    }

    public CustomerContact find(UUID contactId) {
        return contacts.stream().filter(c -> c.id().equals(contactId)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_CONTACT_NOT_FOUND));
    }

    private List<CustomerContact> demoteCurrent() {
        List<CustomerContact> changed = new ArrayList<>();
        contacts.replaceAll(c -> {
            if (!c.primary()) return c;
            CustomerContact demoted = c.withPrimary(false);
            changed.add(demoted);
            return demoted;
        });
        return changed;
    }

    private void requireOwn(CustomerContact contact) {
        if (!contact.customerId().equals(customerId)) {
            throw new IllegalArgumentException("A contact of another customer");
        }
    }
}
