package com.stockflow.customer.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.internal.domain.Customer;
import com.stockflow.customer.internal.domain.CustomerContact;
import com.stockflow.customer.internal.domain.CustomerContactRepository;
import com.stockflow.customer.internal.domain.CustomerContacts;
import com.stockflow.customer.internal.domain.CustomerRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * A customer company's contact people. The back office reads and changes any customer's (the customer module's
 * reads are not split by salesperson: {@code GET /customers/{id}} is not either); a portal customer reads its own and
 * changes none - who Sales call is Sales' list. Every write takes the customer's row lock first, so the primary mark
 * moves one change at a time.
 */
@Service
@Transactional
public class CustomerContactService {

    private final CustomerRepository customers;
    private final CustomerContactRepository contacts;

    CustomerContactService(CustomerRepository customers, CustomerContactRepository contacts) {
        this.customers = customers;
        this.contacts = contacts;
    }

    /** What a contact is given as; {@code primary} asks for the mark (the first contact gets it anyway). */
    public record ContactDetails(String fullName, String jobTitle, String phone, String email, String note,
                                 boolean primary) {
    }

    /** @throws BusinessException {@code CUSTOMER_NOT_FOUND}; {@code NOT_FOUND} for another customer's portal user */
    @Transactional(readOnly = true)
    public List<CustomerContact> list(UUID customerId, UUID actorUserId, boolean backOffice) {
        Customer customer = customers.findById(customerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND));
        if (!backOffice && (actorUserId == null || !actorUserId.equals(customer.userId()))) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return contacts.of(customerId).listed();
    }

    /** The signed-in portal customer's own contacts. */
    @Transactional(readOnly = true)
    public List<CustomerContact> mine(UUID userId) {
        Customer own = customers.findByUserId(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND));
        return contacts.of(own.id()).listed();
    }

    @Auditable(action = AuditAction.CREATE, resourceType = "customer-contact", resourceId = "#result?.id()",
            details = "{customerId: #customerId}")
    public CustomerContact add(UUID customerId, ContactDetails details) {
        lock(customerId);
        CustomerContacts all = contacts.of(customerId);
        CustomerContact added = build(Identifiers.newId(), customerId, details, 0L);
        contacts.saveAll(all.add(added));
        return contacts.of(customerId).find(added.id());
    }

    @Auditable(action = AuditAction.UPDATE, resourceType = "customer-contact", resourceId = "#contactId",
            details = "{customerId: #customerId}")
    public CustomerContact update(UUID customerId, UUID contactId, ContactDetails details, long expectedVersion) {
        lock(customerId);
        CustomerContacts all = contacts.of(customerId);
        CustomerContact current = all.find(contactId);
        contacts.saveAll(all.update(build(contactId, customerId, details, current.version()), expectedVersion));
        return contacts.of(customerId).find(contactId);
    }

    @Auditable(action = AuditAction.UPDATE, resourceType = "customer-contact", resourceId = "#contactId",
            details = "{customerId: #customerId, primary: true}")
    public CustomerContact makePrimary(UUID customerId, UUID contactId) {
        lock(customerId);
        contacts.saveAll(contacts.of(customerId).makePrimary(contactId));
        return contacts.of(customerId).find(contactId);
    }

    @Auditable(action = AuditAction.DELETE, resourceType = "customer-contact", resourceId = "#contactId",
            details = "{customerId: #customerId}")
    public void remove(UUID customerId, UUID contactId) {
        lock(customerId);
        contacts.delete(contacts.of(customerId).remove(contactId));
    }

    /**
     * The contact a new customer starts with, written in the onboarding's transaction (the customer row it names was
     * just inserted there, so no lock is needed).
     */
    void addAtOnboarding(UUID customerId, String contactName, String phone, String email) {
        CustomerContacts none = contacts.of(customerId);
        contacts.saveAll(none.add(CustomerContact.fromOnboarding(Identifiers.newId(), customerId, contactName, phone,
                email)));
    }

    private void lock(UUID customerId) {
        customers.findForUpdate(customerId).orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND));
    }

    private static CustomerContact build(UUID id, UUID customerId, ContactDetails details, long version) {
        try {
            return new CustomerContact(id, customerId, details.fullName(), details.jobTitle(), details.phone(),
                    details.email(), details.note(), details.primary(), version);
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, invalid.getMessage());
        }
    }
}
