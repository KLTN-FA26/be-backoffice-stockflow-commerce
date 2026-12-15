package com.stockflow.notification.internal.service;

import com.stockflow.contracts.CostRequestDueSoon;
import com.stockflow.contracts.CostRequestOpened;
import com.stockflow.contracts.CostRequestOverdue;
import com.stockflow.contracts.CostSheetDigestDue;
import com.stockflow.contracts.CostSheetPublished;
import com.stockflow.contracts.CostSheetsExpiring;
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
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Who is told what about a cost, and in which words (B2.6; KE-HOACH 3.2c, 3.6; BR-Q20, BR-Q22). */
class CostNotificationListenerTest {

    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final Instant DUE = Instant.parse("2026-12-16T03:30:00Z");   // 10:30 in Vietnam
    private static final LocalDate DAY = LocalDate.of(2026, 12, 15);

    private final SalesAudiences audiences = mock(SalesAudiences.class);
    private final StaffDirectory staff = mock(StaffDirectory.class);
    private final SalesStaff salesStaff = mock(SalesStaff.class);
    private final Inbox inbox = mock(Inbox.class);
    private final CostNotificationListener listener = new CostNotificationListener(staff,
            new SalesNotices(audiences, staff, salesStaff), inbox);

    private final UUID accountant = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();

    @BeforeEach
    void audiences() {
        when(staff.activeHolders(CostNotificationListener.ACCOUNTANT, null))
                .thenReturn(List.of(new StaffContact(accountant, "kt@example.com")));
        when(salesStaff.activeSalesManagers()).thenReturn(List.of(manager));
        when(audiences.ofCustomer(CUSTOMER)).thenReturn(Optional.of(new SalesAudience(List.of(owner), false)));
    }

    @Test
    @DisplayName("A request opened or due soon: the Accountant only; keys by request and step")
    void requestToTheAccountant() {
        UUID id = UUID.randomUUID();
        listener.on(new CostRequestOpened(id, "ACME-CUP-01", CUSTOMER, List.of(10, 50), DUE, "QUOTE_REQUEST"));
        listener.on(new CostRequestDueSoon(id, "ACME-CUP-01", CUSTOMER, DUE));

        List<InboxMessage> messages = posted(List.of(accountant), 2);
        assertThat(messages.get(0).title()).isEqualTo("Cần nhập giá vốn ACME-CUP-01 (10, 50 thùng), hạn 10:30 16/12");
        assertThat(messages.get(0).dedupeKey()).isEqualTo("cost-request:" + id + ":opened");
        assertThat(messages.get(0).link()).isEqualTo("/admin/cost-requests");
        assertThat(messages.get(1).title()).contains("ACME-CUP-01").contains("10:30 16/12");
        assertThat(messages.get(1).dedupeKey()).isEqualTo("cost-request:" + id + ":due-soon");
    }

    @Test
    @DisplayName("Overdue: the Accountant and the Sales Managers, in one message; no manager active - the admins")
    void overdueToAccountantAndManagers() {
        UUID id = UUID.randomUUID();
        listener.on(new CostRequestOverdue(id, "ACME-CUP-01", CUSTOMER, DUE));
        InboxMessage message = posted(List.of(accountant, manager), 1).get(0);
        assertThat(message.dedupeKey()).isEqualTo("cost-request:" + id + ":overdue");
        assertThat(message.title()).isEqualTo("Quá hạn nhập giá vốn ACME-CUP-01 (hạn 10:30 16/12)");

        UUID admin = UUID.randomUUID();
        when(salesStaff.activeSalesManagers()).thenReturn(List.of());
        when(salesStaff.activeSystemAdmins()).thenReturn(List.of(admin));
        listener.on(new CostRequestOverdue(id, "ACME-CUP-01", CUSTOMER, DUE));
        ArgumentCaptor<Collection<UUID>> recipients = recipients();
        verify(inbox, org.mockito.Mockito.times(2)).post(recipients.capture(), any());
        assertThat(recipients.getAllValues().get(1)).containsExactly(accountant, admin);
    }

    @Test
    @DisplayName("A sheet entered: the customer's Sales read \"Đã có giá\" - no cost word, no figure; nobody else, the "
            + "Sales Manager least of all")
    void enteredSheetTellsSalesOnly() {
        UUID sheet = UUID.randomUUID();
        listener.on(published(sheet, "ENTERED", null, List.of(UUID.randomUUID()), true));
        InboxMessage message = posted(List.of(owner), 1).get(0);
        assertThat(message.title()).isEqualTo("Đã có giá ACME-CUP-02: gửi báo giá được rồi");
        assertThat(message.dedupeKey()).isEqualTo("cost-sheet:" + sheet + ":sales");
        assertWithoutCost(message);
        verify(salesStaff, never()).activeSalesManagers();
    }

    @Test
    @DisplayName("A copy of the parent's sheet: Sales are told, and the Accountant reads \"Đã chép giá vốn từ <SKU cũ>\"")
    void copiedSheet() {
        UUID sheet = UUID.randomUUID();
        listener.on(published(sheet, "COPIED_FROM_PARENT", "ACME-CUP-01", List.of(), false));
        ArgumentCaptor<Collection<UUID>> recipients = recipients();
        ArgumentCaptor<InboxMessage> messages = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox, org.mockito.Mockito.times(2)).post(recipients.capture(), messages.capture());
        assertThat(recipients.getAllValues()).containsExactly(List.of(owner), List.of(accountant));
        assertWithoutCost(messages.getAllValues().get(0));
        InboxMessage copied = messages.getAllValues().get(1);
        assertThat(copied.title()).startsWith("Đã chép giá vốn từ ACME-CUP-01 sang ACME-CUP-02");
        assertThat(copied.link()).isEqualTo("/admin/cost-sheets/" + sheet);
        assertThat(copied.dedupeKey()).isEqualTo("cost-sheet:" + sheet + ":copied");
    }

    @Test
    @DisplayName("A routine extension tells nobody; one that answered a request tells Sales; a customer with no "
            + "salesperson is not told per sheet (the managers have the digest)")
    void whenSalesAreNotTold() {
        listener.on(published(UUID.randomUUID(), "EXTENDED", null, List.of(), false));
        verify(inbox, never()).post(any(), any());

        listener.on(published(UUID.randomUUID(), "EXTENDED", null, List.of(UUID.randomUUID()), false));
        posted(List.of(owner), 1);

        when(audiences.ofCustomer(CUSTOMER)).thenReturn(Optional.of(new SalesAudience(List.of(manager), true)));
        listener.on(published(UUID.randomUUID(), "ENTERED", null, List.of(), false));
        verify(inbox, org.mockito.Mockito.times(1)).post(any(), any());
    }

    @Test
    @DisplayName("Expiring sheets: one notice a day for the Accountant, those in use first; none on an empty day")
    void expiring() {
        listener.on(new CostSheetsExpiring(DAY, List.of()));
        verify(inbox, never()).post(any(), any());

        listener.on(new CostSheetsExpiring(DAY, List.of(
                new CostSheetsExpiring.Sheet(UUID.randomUUID(), "IDLE-01", CUSTOMER, DAY.plusDays(2), false),
                new CostSheetsExpiring.Sheet(UUID.randomUUID(), "USED-01", CUSTOMER, DAY.plusDays(6), true))));
        InboxMessage message = posted(List.of(accountant), 1).get(0);
        assertThat(message.title()).isEqualTo("2 bảng giá vốn sắp hết hạn");
        assertThat(message.body()).isEqualTo("USED-01 hết hạn 21/12/2026 (đang dùng)\nIDLE-01 hết hạn 17/12/2026");
        assertThat(message.dedupeKey()).isEqualTo("cost-sheets-expiring:2026-12-15");
    }

    @Test
    @DisplayName("The digest: the Sales Managers only, one a day, \"Giữ như bảng trước?\" on a replaced sheet that had "
            + "its own band - not on an extension, whose band follows it; none on an empty day")
    void digest() {
        listener.on(new CostSheetDigestDue(DAY, List.of()));
        verify(inbox, never()).post(any(), any());

        listener.on(new CostSheetDigestDue(DAY, List.of(
                new CostSheetDigestDue.Sheet(UUID.randomUUID(), "NEW-01", CUSTOMER, "ENTERED", false),
                new CostSheetDigestDue.Sheet(UUID.randomUUID(), "BAND-01", CUSTOMER, "ENTERED", true),
                new CostSheetDigestDue.Sheet(UUID.randomUUID(), "EXT-01", CUSTOMER, "EXTENDED", true),
                new CostSheetDigestDue.Sheet(UUID.randomUUID(), "COPY-01", CUSTOMER, "COPIED_FROM_PARENT", false))));
        InboxMessage message = posted(List.of(manager), 1).get(0);
        assertThat(message.title()).isEqualTo("Giá vốn mới ngày 15/12/2026: 4 bảng");
        assertThat(message.body()).isEqualTo("NEW-01 (nhập mới)\nBAND-01 (nhập mới) - Giữ như bảng trước?\n"
                + "EXT-01 (gia hạn)\nCOPY-01 (chép từ mã cũ)");
        assertThat(message.dedupeKey()).isEqualTo("cost-sheet-digest:2026-12-15");
        assertThat(message.link()).isEqualTo("/admin/cost-sheets");
        verify(staff, never()).activeHolders(eq(CostNotificationListener.ACCOUNTANT), any());
    }

    @Test
    @DisplayName("A long list is cut before the body's limit with \"... và N mã khác\", every line accounted for")
    void longListIsCut() {
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        List<String> lines = IntStream.range(0, 200).mapToObj(i -> "SKU-%03d (nhập mới)".formatted(i)).toList();
        String body = CostNotificationListener.body(texts, lines);
        assertThat(body.length()).isLessThanOrEqualTo(InboxMessage.BODY_MAX);
        String[] kept = body.split("\n");
        String last = kept[kept.length - 1];
        assertThat(last).startsWith("... và ").endsWith(" mã khác");
        int more = Integer.parseInt(last.replaceAll("\\D", ""));
        assertThat(kept.length - 1 + more).isEqualTo(200);
        assertThat(CostNotificationListener.body(texts, lines.subList(0, 3)).split("\n")).hasSize(3);
    }

    @Test
    @DisplayName("SOAT-CODE-3 #7: a sheet leaving counts of the SKU's request unpriced tells Sales which still wait - "
            + "never that the quote can be sent - with no cost word")
    void partlyPricedSheet() {
        UUID sheet = UUID.randomUUID();
        listener.on(new CostSheetPublished(sheet, "ACME-CUP-02", CUSTOMER, DAY.plusDays(30), "ENTERED", null, List.of(),
                false, null, Instant.now(), List.of(10, 20)));

        InboxMessage message = posted(List.of(owner), 1).get(0);
        assertThat(message.title()).isEqualTo("Đã có giá ACME-CUP-02 cho một phần số thùng: còn chờ 10, 20 thùng");
        assertThat(message.title()).doesNotContain("gửi báo giá được");
        assertThat(message.dedupeKey()).isEqualTo("cost-sheet:" + sheet + ":sales");
        assertWithoutCost(message);
    }

    @Test
    @DisplayName("SOAT-CODE-3 #8: twenty ten-digit counts and a 64-character SKU still make a title within its limit")
    void longTitleFits() {
        List<Integer> counts = IntStream.range(0, 20).mapToObj(i -> 2_000_000_000 + i).toList();
        InboxMessage opened = CostNotificationListener.opened(new CostRequestOpened(UUID.randomUUID(), "S".repeat(64),
                CUSTOMER, counts, DUE, "SALES_ASK"));
        assertThat(opened.title().length()).isLessThanOrEqualTo(InboxMessage.TITLE_MAX);
        assertThat(opened.title()).contains("2000000000, 2000000001, 2000000002, 2000000003, 2000000004 +15");
        assertThat(CostNotificationListener.counts(List.of(10, 20))).isEqualTo("10, 20");
        assertThat(CostNotificationListener.fit("x".repeat(500))).hasSize(InboxMessage.TITLE_MAX).endsWith("\u2026");
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private static CostSheetPublished published(UUID sheet, String origin, String sourceSku, List<UUID> fulfilled,
                                                boolean previousOverride) {
        return new CostSheetPublished(sheet, "ACME-CUP-02", CUSTOMER, DAY.plusDays(30), origin, sourceSku, fulfilled,
                previousOverride, null, Instant.now());
    }

    private static void assertWithoutCost(InboxMessage message) {
        String text = (message.title() + " " + (message.body() == null ? "" : message.body())).toLowerCase(Locale.ROOT);
        assertThat(text).doesNotContain("giá vốn").doesNotContain("biên").doesNotContain("%")
                .doesNotContain("sàn").doesNotContainPattern("\\d{3,}");
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Collection<UUID>> recipients() {
        return ArgumentCaptor.forClass(Collection.class);
    }

    private List<InboxMessage> posted(List<UUID> expectedRecipients, int times) {
        ArgumentCaptor<Collection<UUID>> recipients = recipients();
        ArgumentCaptor<InboxMessage> messages = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox, org.mockito.Mockito.times(times)).post(recipients.capture(), messages.capture());
        recipients.getAllValues().forEach(r -> assertThat(new ArrayList<>(r)).containsExactlyElementsOf(
                expectedRecipients));
        return messages.getAllValues();
    }
}
