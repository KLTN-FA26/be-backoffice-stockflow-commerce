package com.stockflow.customer.internal.domain;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * One person to deal with at a customer company. The customer's own e-mail - what its portal account signs in with -
 * is not a contact and never changes with them; a contact is who to call, the primary one who to call first.
 *
 * <p>Rules, stated again as CHECK constraints of {@code customer.customer_contact}: a name, a phone or an e-mail, each
 * text either absent or not blank. The rules across one customer's contacts (exactly one primary, at most
 * {@link CustomerContacts#LIMIT}) are {@link CustomerContacts}'.</p>
 */
public final class CustomerContact {

    /** Same pattern as {@code ck_customer_contact_phone}. */
    static final Pattern PHONE = Pattern.compile("^\\+?[0-9][0-9 .()-]{5,30}$");
    /** Same pattern as {@code ck_customer_contact_email}: a shape check, not a deliverability promise. */
    static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final UUID id;
    private final UUID customerId;
    private final String fullName;
    private final String jobTitle;
    private final String phone;
    private final String email;
    private final String note;
    private final boolean primary;
    private final long version;

    public CustomerContact(UUID id, UUID customerId, String fullName, String jobTitle, String phone, String email,
                           String note, boolean primary, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.customerId = Objects.requireNonNull(customerId, "customerId");
        this.fullName = required(fullName, 200, "fullName");
        this.jobTitle = optional(jobTitle, 100, "jobTitle");
        this.note = optional(note, 1000, "note");
        String cleanPhone = optional(phone, 32, "phone");
        if (cleanPhone != null && !PHONE.matcher(cleanPhone).matches()) {
            throw new IllegalArgumentException("phone is not a phone number");
        }
        String cleanEmail = optional(email, 320, "email");
        if (cleanEmail != null) cleanEmail = cleanEmail.toLowerCase(java.util.Locale.ROOT);
        if (cleanEmail != null && !EMAIL.matcher(cleanEmail).matches()) {
            throw new IllegalArgumentException("email is not an e-mail address");
        }
        if (cleanPhone == null && cleanEmail == null) {
            throw new IllegalArgumentException("A contact needs a phone or an e-mail");
        }
        this.phone = cleanPhone;
        this.email = cleanEmail;
        this.primary = primary;
        this.version = version;
    }

    /**
     * The contact a customer is onboarded with: the person Sales typed, with the customer's e-mail and phone. A phone
     * the contact rule refuses is left out rather than failing the onboarding - the customer row keeps it as typed.
     */
    public static CustomerContact fromOnboarding(UUID id, UUID customerId, String contactName, String phone,
                                                 String email) {
        String usablePhone = phone != null && PHONE.matcher(phone.strip()).matches() ? phone.strip() : null;
        return new CustomerContact(id, customerId, contactName, null, usablePhone, email, null, true, 0L);
    }

    CustomerContact withPrimary(boolean value) {
        return new CustomerContact(id, customerId, fullName, jobTitle, phone, email, note, value, version);
    }

    public UUID id() { return id; }
    public UUID customerId() { return customerId; }
    public String fullName() { return fullName; }
    public String jobTitle() { return jobTitle; }
    public String phone() { return phone; }
    public String email() { return email; }
    public String note() { return note; }
    public boolean primary() { return primary; }
    public long version() { return version; }

    private static String required(String value, int max, String field) {
        String clean = optional(value, max, field);
        if (clean == null) throw new IllegalArgumentException(field + " is required");
        return clean;
    }

    private static String optional(String value, int max, String field) {
        if (value == null || value.isBlank()) return null;
        String clean = value.strip();
        if (clean.length() > max) throw new IllegalArgumentException(field + " is longer than " + max);
        return clean;
    }
}
