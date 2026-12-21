package com.stockflow.customer.internal.repository;

import com.stockflow.customer.internal.domain.CustomerContact;
import com.stockflow.customer.internal.domain.CustomerContactRepository;
import com.stockflow.customer.internal.domain.CustomerContacts;
import com.stockflow.customer.internal.entity.CustomerContactJpaEntity;
import org.springframework.stereotype.Repository;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Adapts {@link CustomerContactRepository} onto {@link CustomerContactJpaRepository}. */
@Repository
class CustomerContactRepositoryAdapter implements CustomerContactRepository {

    private final CustomerContactJpaRepository rows;

    CustomerContactRepositoryAdapter(CustomerContactJpaRepository rows) {
        this.rows = rows;
    }

    @Override
    public CustomerContacts of(UUID customerId) {
        return new CustomerContacts(customerId, rows.findByCustomerId(customerId).stream()
                .map(CustomerContactRepositoryAdapter::toDomain).toList());
    }

    @Override
    public void saveAll(List<CustomerContact> changed) {
        // Demotions first, each flushed: the partial unique index on the primary is not deferrable.
        for (CustomerContact contact : changed.stream()
                .sorted(Comparator.comparing(CustomerContact::primary)).toList()) {
            CustomerContactJpaEntity row = rows.findById(contact.id())
                    .orElseGet(() -> new CustomerContactJpaEntity(contact.id(), contact.customerId()));
            row.apply(contact.fullName(), contact.jobTitle(), contact.phone(), contact.email(), contact.note(),
                    contact.primary());
            rows.saveAndFlush(row);
        }
    }

    @Override
    public void delete(CustomerContact contact) {
        rows.findById(contact.id()).ifPresent(row -> {
            rows.delete(row);
            rows.flush();
        });
    }

    private static CustomerContact toDomain(CustomerContactJpaEntity row) {
        return new CustomerContact(row.getId(), row.getCustomerId(), row.getFullName(), row.getJobTitle(),
                row.getPhone(), row.getEmail(), row.getNote(), row.isPrimary(), row.getVersion());
    }
}
