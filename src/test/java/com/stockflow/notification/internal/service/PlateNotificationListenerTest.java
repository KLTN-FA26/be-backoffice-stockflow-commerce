package com.stockflow.notification.internal.service;

import com.stockflow.contracts.PlateMakingUnpaid;
import com.stockflow.contracts.PlatePriceMissing;
import com.stockflow.contracts.PlateSetExpiring;
import com.stockflow.identity.api.SalesStaff;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Who is told that a plate set's storage ends soon, and in which words (B3.4; LUONG-NGHIEP-VU 4.4). */
class PlateNotificationListenerTest {

    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate KEEP_UNTIL = LocalDate.of(2027, 1, 15);

    private final SalesAudiences audiences = mock(SalesAudiences.class);
    private final StaffDirectory staff = mock(StaffDirectory.class);
    private final SalesStaff salesStaff = mock(SalesStaff.class);
    private final Inbox inbox = mock(Inbox.class);
    private final PlateNotificationListener listener = new PlateNotificationListener(staff,
            new SalesNotices(audiences, staff, salesStaff), inbox);

    private final UUID coordinator = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();

    @BeforeEach
    void audiences() {
        when(staff.activeHolders(PlateNotificationListener.COORDINATOR, null))
                .thenReturn(List.of(new StaffContact(coordinator, "dp@example.com")));
        when(audiences.ofCustomer(CUSTOMER)).thenReturn(Optional.of(new SalesAudience(List.of(owner), false)));
    }

    @Test
    @DisplayName("The coordinator and the customer's salesperson, each their own words and key; no cost anywhere")
    void coordinatorAndSales() {
        UUID set = UUID.randomUUID();
        listener.on(new PlateSetExpiring(set, List.of("ACME-CUP-01"), CUSTOMER, KEEP_UNTIL, DAY));

        List<Posted> posted = posted(2);
        assertThat(posted.get(0).recipients()).containsExactly(coordinator);
        InboxMessage toCoordinator = posted.get(0).message();
        assertThat(toCoordinator.title()).isEqualTo("Khuôn của ACME-CUP-01 lưu đến 15/01/2027, còn 30 ngày");
        assertThat(toCoordinator.link()).isEqualTo("/admin/plate-sets/" + set);
        assertThat(toCoordinator.severity()).isEqualTo(InboxSeverity.WARN);
        assertThat(toCoordinator.dedupeKey()).isEqualTo("plate-set-expiring:" + set + ":2027-01-15:coordinator");

        assertThat(posted.get(1).recipients()).containsExactly(owner);
        InboxMessage toSales = posted.get(1).message();
        assertThat(toSales.title()).isEqualTo("Khuôn của ACME-CUP-01 lưu đến 15/01/2027: nhắc khách đặt lại trước "
                + "ngày này");
        assertThat(toSales.body()).isNull();
        assertThat(toSales.link()).isEqualTo("/admin/quotes");
        assertThat(toSales.dedupeKey()).isEqualTo("plate-set-expiring:" + set + ":2027-01-15:sales");
        for (InboxMessage message : List.of(toCoordinator, toSales)) {
            assertThat(message.category()).isEqualTo("PLATE");
            assertThat(message.title().toLowerCase()).doesNotContain("tiền").doesNotContain("giá")
                    .doesNotContain("chi phí").doesNotContain("đ ");
        }
    }

    @Test
    @DisplayName("A customer with no salesperson: the managers, marked \"cần phân công\"; no customer: the "
            + "coordinator only")
    void managersOrNobody() {
        when(audiences.ofCustomer(CUSTOMER)).thenReturn(Optional.of(new SalesAudience(List.of(manager), true)));
        listener.on(new PlateSetExpiring(UUID.randomUUID(), List.of("ACME-CUP-01", "ACME-CUP-02", "ACME-CUP-03"),
                CUSTOMER, KEEP_UNTIL, KEEP_UNTIL));
        List<Posted> posted = posted(2);
        assertThat(posted.get(0).message().title()).isEqualTo("Khuôn của ACME-CUP-01 và 2 mã khác lưu đến 15/01/2027, "
                + "còn 0 ngày");
        assertThat(posted.get(1).recipients()).containsExactly(manager);
        assertThat(posted.get(1).message().body()).startsWith("Cần phân công");

        listener.on(new PlateSetExpiring(UUID.randomUUID(), List.of("ACME-CUP-09"), null, KEEP_UNTIL, DAY));
        ArgumentCaptor<Collection<UUID>> recipients = recipients();
        verify(inbox, times(3)).post(recipients.capture(), any());
        assertThat(recipients.getAllValues().get(2)).containsExactly(coordinator);
    }

    @Test
    @DisplayName("A new period of the same set is a new key, the same period the same key")
    void keysByPeriod() {
        UUID set = UUID.randomUUID();
        PlateSetExpiring first = new PlateSetExpiring(set, List.of("ACME-CUP-01"), CUSTOMER, KEEP_UNTIL, DAY);
        PlateSetExpiring replay = new PlateSetExpiring(set, List.of("ACME-CUP-01"), CUSTOMER, KEEP_UNTIL,
                DAY.plusDays(1));
        PlateSetExpiring extended = new PlateSetExpiring(set, List.of("ACME-CUP-01"), CUSTOMER,
                KEEP_UNTIL.plusMonths(3), DAY.plusMonths(3));
        assertThat(PlateNotificationListener.dedupeKey(replay, "sales"))
                .isEqualTo(PlateNotificationListener.dedupeKey(first, "sales"));
        assertThat(PlateNotificationListener.dedupeKey(extended, "sales"))
                .isNotEqualTo(PlateNotificationListener.dedupeKey(first, "sales"));
    }

    @Test
    @DisplayName("SOAT-CODE-8 BLOCKER, C5: a making nobody pays for - the Sales of each order printing with the plates "
            + "and the managers, at once, each once per order and making; no figure")
    void makingUnpaid() {
        UUID set = UUID.randomUUID();
        UUID cancelled = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        when(audiences.ofOrder(other)).thenReturn(Optional.of(new SalesAudience(List.of(owner), false)));
        when(audiences.ofOrder(third)).thenReturn(Optional.empty());
        when(salesStaff.activeSalesManagers()).thenReturn(List.of(manager));
        listener.on(new PlateMakingUnpaid(set, List.of("ACME-CUP-01"), PlateMakingUnpaid.Cause.CARRIER_CANCELLED,
                cancelled, "SO-2612-0001", List.of(new PlateMakingUnpaid.OrderRef(other, "SO-2612-0002"),
                new PlateMakingUnpaid.OrderRef(third, "SO-2612-0003")), DAY));

        List<Posted> posted = posted(3);
        assertThat(posted.get(0).recipients()).containsExactly(owner);
        assertThat(posted.get(0).message().title()).contains("ACME-CUP-01").contains("SO-2612-0002");
        assertThat(posted.get(0).message().body()).as("why: the order that paid was cancelled").contains("SO-2612-0001");
        assertThat(posted.get(0).message().dedupeKey()).isEqualTo("plate-making-unpaid:" + set + ":" + other);
        assertThat(posted.get(1).recipients()).containsExactly(manager);
        assertThat(posted.get(1).message().dedupeKey()).isEqualTo("plate-making-unpaid:" + set + ":" + other
                + ":managers");
        assertThat(posted.get(2).recipients()).as("an order nobody looks after: the managers still hear of it")
                .containsExactly(manager);
        assertThat(posted.get(2).message().dedupeKey()).isEqualTo("plate-making-unpaid:" + set + ":" + third
                + ":managers");
        for (Posted p : posted) {
            assertThat(p.message().category()).isEqualTo("PLATE");
            assertThat(p.message().title() + p.message().body()).as("no figure: no cost to Sales")
                    .doesNotContainPattern("\\d{3}[.,]?\\d{3}");
        }
    }

    @Test
    @DisplayName("A print method with no plate price: the Sales Managers, once while its list stays as it is, again once it "
            + "changed; the method named, no figure")
    void priceMissing() {
        when(salesStaff.activeSalesManagers()).thenReturn(List.of(manager));
        listener.on(new PlatePriceMissing("FLEXO", "In flexo", null));

        List<Posted> posted = posted(1);
        assertThat(posted.get(0).recipients()).containsExactly(manager);
        InboxMessage message = posted.get(0).message();
        assertThat(message.category()).isEqualTo("PLATE");
        assertThat(message.title()).contains("In flexo");
        assertThat(message.link()).isEqualTo("/admin/plate-prices");
        assertThat(message.dedupeKey()).isEqualTo("plate-price-missing:FLEXO:never");
        assertThat(message.title() + message.body()).doesNotContainPattern("\\d");

        Instant removed = Instant.parse("2026-12-23T03:00:00Z");
        String after = PlateNotificationListener.priceMissing(new PlatePriceMissing("FLEXO", "In flexo", removed))
                .dedupeKey();
        assertThat(after).isEqualTo("plate-price-missing:FLEXO:" + removed.toEpochMilli())
                .isNotEqualTo(message.dedupeKey());
    }

    @Test
    @DisplayName("C5: the same order told of the same making by another path gets the same key - told once")
    void oneNoticePerOrderAndMaking() {
        UUID set = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        PlateMakingUnpaid.OrderRef ref = new PlateMakingUnpaid.OrderRef(order, "SO-2612-0004");
        PlateMakingUnpaid needs = new PlateMakingUnpaid(set, List.of("ACME-CUP-01"),
                PlateMakingUnpaid.Cause.ORDER_NEEDS_IT, null, null, List.of(ref), DAY);
        PlateMakingUnpaid made = new PlateMakingUnpaid(set, List.of("ACME-CUP-01"),
                PlateMakingUnpaid.Cause.ORDER_MADE_IT, null, null, List.of(ref), DAY.plusDays(3));
        assertThat(PlateNotificationListener.makingUnpaid(made, ref).dedupeKey())
                .isEqualTo(PlateNotificationListener.makingUnpaid(needs, ref).dedupeKey());
        assertThat(PlateNotificationListener.makingUnpaidManagers(made, ref).dedupeKey())
                .isEqualTo(PlateNotificationListener.makingUnpaidManagers(needs, ref).dedupeKey());
        assertThat(PlateNotificationListener.makingUnpaid(made, ref).body()).isNotEqualTo(
                PlateNotificationListener.makingUnpaid(needs, ref).body());
    }

    @Test
    @DisplayName("SOAT-CODE-13 N1: a making given back because a supplement took its SKU off the order paying for it "
            + "says which order no longer prints with the plates")
    void makingDroppedBySupplement() {
        UUID set = UUID.randomUUID();
        PlateMakingUnpaid.OrderRef ref = new PlateMakingUnpaid.OrderRef(UUID.randomUUID(), "SO-2612-0006");
        PlateMakingUnpaid dropped = new PlateMakingUnpaid(set, List.of("ACME-CUP-01"),
                PlateMakingUnpaid.Cause.CARRIER_DROPPED, UUID.randomUUID(), "SO-2612-0005", List.of(ref), DAY);
        assertThat(PlateNotificationListener.makingUnpaid(dropped, ref).body()).contains("SO-2612-0005")
                .isNotEqualTo(PlateNotificationListener.makingUnpaid(new PlateMakingUnpaid(set, List.of("ACME-CUP-01"),
                        PlateMakingUnpaid.Cause.CARRIER_CANCELLED, UUID.randomUUID(), "SO-2612-0005", List.of(ref),
                        DAY), ref).body());
        assertThat(PlateNotificationListener.makingUnpaid(dropped, ref).dedupeKey())
                .isEqualTo("plate-making-unpaid:" + set + ":" + ref.orderId());
    }

    private record Posted(Collection<UUID> recipients, InboxMessage message) {
    }

    private List<Posted> posted(int count) {
        ArgumentCaptor<Collection<UUID>> recipients = recipients();
        ArgumentCaptor<InboxMessage> messages = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox, times(count)).post(recipients.capture(), messages.capture());
        return java.util.stream.IntStream.range(0, count)
                .mapToObj(i -> new Posted(recipients.getAllValues().get(i), messages.getAllValues().get(i))).toList();
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Collection<UUID>> recipients() {
        return ArgumentCaptor.forClass(Collection.class);
    }
}
