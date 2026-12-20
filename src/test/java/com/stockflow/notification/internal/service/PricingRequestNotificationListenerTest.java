package com.stockflow.notification.internal.service;

import com.stockflow.contracts.PricingRequestCosted;
import com.stockflow.contracts.PricingRequestCreated;
import com.stockflow.contracts.PricingRequestReturned;
import com.stockflow.contracts.PricingRequestFeasibilityConfirmed;
import com.stockflow.contracts.PricingRequestStepDueSoon;
import com.stockflow.contracts.PricingRequestStepOverdue;
import com.stockflow.identity.api.SalesStaff;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.SalesAudiences;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Who is told what about a pricing request, and in which words (HOP-DONG-API §13). */
class PricingRequestNotificationListenerTest {

    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final Instant DUE = Instant.parse("2026-12-16T03:30:00Z");   // 10:30 in Vietnam
    private static final String NUMBER = "YCG-20261216-0001";

    private final SalesAudiences audiences = mock(SalesAudiences.class);
    private final StaffDirectory staff = mock(StaffDirectory.class);
    private final SalesStaff salesStaff = mock(SalesStaff.class);
    private final Inbox inbox = mock(Inbox.class);
    private final PricingRequestNotificationListener listener = new PricingRequestNotificationListener(staff,
            new SalesNotices(audiences, staff, salesStaff), inbox);

    private final UUID coordinator = UUID.randomUUID();
    private final UUID accountant = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID confirmer = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();

    @BeforeEach
    void audiences() {
        when(staff.activeHolders(PricingRequestNotificationListener.COORDINATOR, null))
                .thenReturn(List.of(new StaffContact(coordinator, "dp@example.com")));
        when(staff.activeHolders(PricingRequestNotificationListener.ACCOUNTANT, null))
                .thenReturn(List.of(new StaffContact(accountant, "kt@example.com")));
        when(salesStaff.activeSalesManagers()).thenReturn(List.of(manager));
        when(audiences.ofCustomer(CUSTOMER)).thenReturn(Optional.of(new SalesAudience(List.of(owner), false)));
    }

    @Test
    @DisplayName("Forwarded: the coordinators; a revision's number carries its suffix")
    void forwardedToTheCoordinator() {
        listener.on(new PricingRequestCreated(id, NUMBER, 2, CUSTOMER, "REORDER", null, DUE, Instant.now()));
        InboxMessage message = posted(List.of(coordinator));
        assertThat(message.category()).isEqualTo("PRICING_REQUEST_FORWARDED");
        assertThat(message.title())
                .isEqualTo("Yêu cầu tính giá " + NUMBER + "/2 chờ xác nhận đáp ứng lịch giao, hạn 10:30 16/12");
        assertThat(message.link()).isEqualTo("/admin/pricing-requests/" + id);
        assertThat(message.dedupeKey()).isEqualTo("pricing-request:" + id + ":forwarded:2");
    }

    @Test
    @DisplayName("Confirmed feasible: the Accountants; confirmed with reused costs tells nobody here")
    void routedToTheAccountant() {
        listener.on(new PricingRequestFeasibilityConfirmed(id, NUMBER, CUSTOMER, DUE, false, Instant.now()));
        InboxMessage routed = posted(List.of(accountant));
        assertThat(routed.category()).isEqualTo("PRICING_REQUEST_ROUTED");
        assertThat(routed.link()).as("the costing screen, where the cost is typed")
                .isEqualTo("/admin/cost-sheets/pricing-requests/" + id);

        Inbox untouched = mock(Inbox.class);
        new PricingRequestNotificationListener(staff, new SalesNotices(audiences, staff, salesStaff), untouched)
                .on(new PricingRequestFeasibilityConfirmed(id, NUMBER, CUSTOMER, DUE, true, Instant.now()));
        verify(untouched, never()).post(any(), any());
    }

    @Test
    @DisplayName("Costed and returned: the one who confirmed it and the customer's Sales - no cost word, no figure")
    void costedAndReturnedToSales() {
        listener.on(new PricingRequestCosted(id, NUMBER, CUSTOMER, confirmer, null, LocalDate.of(2027, 1, 15),
                List.of(), Instant.now()));
        InboxMessage costed = posted(List.of(confirmer, owner));
        assertThat(costed.title()).isEqualTo("Đã có giá yêu cầu " + NUMBER + ": lập báo giá được rồi");
        assertThat(costed.title()).doesNotContain("giá vốn");
    }

    @Test
    @DisplayName("Costed where an earlier cost of a SKU had its own band: the Sales Managers are told which SKUs to look "
            + "at again, besides Sales' notice")
    void costedWithEarlierBandsTellsTheManagers() {
        listener.on(new PricingRequestCosted(id, NUMBER, CUSTOMER, confirmer, null, LocalDate.of(2027, 1, 15),
                List.of("LY-01", "LY-02"), Instant.now()));
        ArgumentCaptor<Collection<UUID>> recipients = recipients();
        ArgumentCaptor<InboxMessage> messages = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox, org.mockito.Mockito.times(2)).post(recipients.capture(), messages.capture());
        assertThat(recipients.getAllValues().get(0)).containsExactly(confirmer, owner);
        assertThat(recipients.getAllValues().get(1)).containsExactly(manager);
        InboxMessage bands = messages.getAllValues().get(1);
        assertThat(bands.title()).isEqualTo("Yêu cầu xin giá " + NUMBER + " đã có giá vốn mới: LY-01, LY-02 từng có "
                + "biên riêng - xem lại biên");
        assertThat(bands.dedupeKey()).isEqualTo("pricing-request:" + id + ":costed:bands");
        assertThat(bands.link()).isEqualTo("/admin/pricing-requests/" + id);
    }

    @Test
    @DisplayName("Returned from costing names the step; overdue goes to the step's holders and the managers")
    void returnedAndOverdue() {
        Instant at = Instant.now();
        listener.on(new PricingRequestReturned(id, NUMBER, CUSTOMER, "COSTING", confirmer, at));
        InboxMessage returned = posted(List.of(confirmer, owner));
        assertThat(returned.title()).isEqualTo("Yêu cầu tính giá " + NUMBER + " bị trả lại ở bước nhập giá vốn");

        Inbox overdueInbox = mock(Inbox.class);
        PricingRequestNotificationListener other = new PricingRequestNotificationListener(staff,
                new SalesNotices(audiences, staff, salesStaff), overdueInbox);
        other.on(new PricingRequestStepOverdue(id, NUMBER, "ROUTING", DUE));
        ArgumentCaptor<Collection<UUID>> recipients = recipients();
        ArgumentCaptor<InboxMessage> messages = ArgumentCaptor.forClass(InboxMessage.class);
        verify(overdueInbox).post(recipients.capture(), messages.capture());
        assertThat(recipients.getValue()).containsExactly(coordinator, manager);
        assertThat(messages.getValue().title())
                .isEqualTo("Quá hạn xác nhận đáp ứng yêu cầu " + NUMBER + " (hạn 10:30 16/12)");
        assertThat(messages.getValue().link()).as("the coordinator's step: the request's page")
                .isEqualTo("/admin/pricing-requests/" + id);

        Inbox soonInbox = mock(Inbox.class);
        new PricingRequestNotificationListener(staff, new SalesNotices(audiences, staff, salesStaff), soonInbox)
                .on(new PricingRequestStepDueSoon(id, NUMBER, "COSTING", DUE));
        ArgumentCaptor<Collection<UUID>> soon = recipients();
        verify(soonInbox).post(soon.capture(), any());
        assertThat(soon.getValue()).containsExactly(accountant);
    }

    private InboxMessage posted(List<UUID> expected) {
        ArgumentCaptor<Collection<UUID>> recipients = recipients();
        ArgumentCaptor<InboxMessage> messages = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(recipients.capture(), messages.capture());
        assertThat(recipients.getValue()).containsExactlyElementsOf(expected);
        return messages.getValue();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<Collection<UUID>> recipients() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Collection.class);
    }
}
