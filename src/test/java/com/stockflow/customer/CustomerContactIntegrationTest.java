package com.stockflow.customer;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.customer.internal.domain.CustomerContact;
import com.stockflow.customer.internal.service.CustomerContactService;
import com.stockflow.customer.internal.service.CustomerContactService.ContactDetails;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.RedisContainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Customer contacts against the real table and its deferred one-primary trigger: the migration gave the demo customers
 * their primary contact, moving the mark writes the demotion first, the primary is kept, and a portal user reads only
 * its own customer's list.
 */
@IntegrationTest
@Import({PostgresContainer.class, RedisContainer.class})
class CustomerContactIntegrationTest {

    @Autowired CustomerContactService contacts;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;

    @Test
    void theDemoCustomerStartsWithOnePrimaryContact() {
        assertThat(contacts.list(com.stockflow.support.DemoData.CUSTOMER_ID, null, true))
                .filteredOn(CustomerContact::primary).hasSize(1);
    }

    @Test
    void theMarkMovesWholeAndThePrimaryIsKept() {
        UUID customer = customer(null);
        CustomerContact first = contacts.add(customer, details("Nguyen Van An", false));
        assertThat(first.primary()).isTrue();
        CustomerContact second = contacts.add(customer, details("Tran Thi Binh", true));
        assertThat(second.primary()).isTrue();
        List<CustomerContact> listed = contacts.list(customer, null, true);
        assertThat(listed).extracting(CustomerContact::fullName).containsExactly("Tran Thi Binh", "Nguyen Van An");
        assertThat(listed).filteredOn(CustomerContact::primary).hasSize(1);

        assertThatThrownBy(() -> contacts.remove(customer, second.id())).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.CUSTOMER_CONTACT_PRIMARY_REQUIRED);
        contacts.makePrimary(customer, first.id());
        contacts.remove(customer, second.id());
        CustomerContact renamed = contacts.update(customer, first.id(),
                new ContactDetails("Nguyen Van An", "Truong phong mua hang", "0901234567", null, "Goi buoi sang", true),
                contacts.list(customer, null, true).get(0).version());
        assertThat(renamed.jobTitle()).isEqualTo("Truong phong mua hang");
        assertThatThrownBy(() -> contacts.update(customer, first.id(), details("X", true), 99L))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
    }

    @Test
    void aPortalUserReadsOnlyItsOwnCustomersContacts() {
        UUID owner = account();
        UUID customer = customer(owner);
        contacts.add(customer, details("Le Van Cuong", false));
        assertThat(contacts.list(customer, owner, false)).hasSize(1);
        assertThat(contacts.mine(owner)).hasSize(1);
        assertThatThrownBy(() -> contacts.list(customer, account(), false))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> contacts.add(UUID.randomUUID(), details("Ghost", false)))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.CUSTOMER_NOT_FOUND);
        assertThatThrownBy(() -> contacts.add(customer, new ContactDetails("No way to reach", null, null, null, null,
                false))).extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    private static ContactDetails details(String name, boolean primary) {
        return new ContactDetails(name, null, "0901234567", null, null, primary);
    }

    private UUID customer(UUID userId) {
        UUID id = Identifiers.newId();
        write("""
                INSERT INTO customer.customer(id, user_id, full_name, email, status, version, created_at)
                VALUES (?, ?, 'Contact Co', ?, 'ACTIVE', 0, now())""", id, userId, "co-" + id + "@example.test");
        return id;
    }

    private UUID account() {
        UUID id = Identifiers.newId();
        write("""
                INSERT INTO identity.app_user(id, username, email, password_hash, full_name, status, version, created_at)
                VALUES (?, ?, ?, NULL, 'Contact owner', 'ACTIVE', 0, now())""", id, "u-" + id, "u-" + id + "@example.test");
        return id;
    }

    /** The test's own rows, committed: outside a transaction the connection (auto-commit off) would discard them. */
    private void write(String sql, Object... args) {
        tx.executeWithoutResult(status -> jdbc.update(sql, args));
    }
}
