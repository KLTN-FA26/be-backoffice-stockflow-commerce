package com.stockflow.customer.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CustomerContactsTest {

    private final UUID customer = UUID.randomUUID();

    private CustomerContact contact(String name, boolean primary) {
        return new CustomerContact(UUID.randomUUID(), customer, name, null, "0901234567", null, null, primary, 0L);
    }

    @Test
    void theFirstContactIsPrimaryAndMarkingAnotherMovesTheMark() {
        CustomerContacts all = new CustomerContacts(customer, List.of());
        CustomerContact first = contact("An", false);
        assertThat(all.add(first)).singleElement().extracting(CustomerContact::primary).isEqualTo(true);
        CustomerContact second = contact("Binh", true);
        List<CustomerContact> changed = all.add(second);
        // The demotion is written first.
        assertThat(changed).extracting(CustomerContact::fullName, CustomerContact::primary)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("An", false),
                        org.assertj.core.groups.Tuple.tuple("Binh", true));
        assertThat(all.listed()).extracting(CustomerContact::fullName).containsExactly("Binh", "An");
        assertThat(all.listed()).filteredOn(CustomerContact::primary).hasSize(1);
    }

    @Test
    void thePrimaryIsNeitherUnmarkedNorRemovedWhileOthersRemain() {
        CustomerContact primary = contact("An", true);
        CustomerContact other = contact("Binh", false);
        CustomerContacts all = new CustomerContacts(customer, List.of(primary, other));
        CustomerContact unmarked = new CustomerContact(primary.id(), customer, "An", null, "0901234567", null, null,
                false, 0L);
        assertThatThrownBy(() -> all.update(unmarked, 0L)).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.CUSTOMER_CONTACT_PRIMARY_REQUIRED);
        assertThatThrownBy(() -> all.remove(primary.id())).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.CUSTOMER_CONTACT_PRIMARY_REQUIRED);
        all.remove(other.id());
        assertThat(all.remove(primary.id()).id()).isEqualTo(primary.id());
    }

    @Test
    void aStaleVersionAnUnknownContactAndTheLimitAreRefused() {
        CustomerContact primary = contact("An", true);
        CustomerContacts all = new CustomerContacts(customer, List.of(primary));
        assertThatThrownBy(() -> all.update(primary, 3L)).extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        assertThatThrownBy(() -> all.makePrimary(UUID.randomUUID()))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.CUSTOMER_CONTACT_NOT_FOUND);
        for (int i = 1; i < CustomerContacts.LIMIT; i++) all.add(contact("C" + i, false));
        assertThatThrownBy(() -> all.add(contact("Too many", false)))
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.CUSTOMER_CONTACT_LIMIT_REACHED);
    }

    @Test
    void aContactNeedsANameAndAPhoneOrAnEmail() {
        assertThatThrownBy(() -> new CustomerContact(UUID.randomUUID(), customer, " ", null, "0901234567", null, null,
                false, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CustomerContact(UUID.randomUUID(), customer, "An", null, null, null, null,
                false, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CustomerContact(UUID.randomUUID(), customer, "An", null, "abc", null, null,
                false, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new CustomerContact(UUID.randomUUID(), customer, " An ", " ", null, "AN@Example.TEST", null,
                false, 0L)).satisfies(c -> {
                    assertThat(c.fullName()).isEqualTo("An");
                    assertThat(c.jobTitle()).isNull();
                    assertThat(c.email()).isEqualTo("an@example.test");
                });
        assertThat(CustomerContact.fromOnboarding(UUID.randomUUID(), customer, "An", "not a phone", "a@b.vn").phone())
                .isNull();
    }
}
