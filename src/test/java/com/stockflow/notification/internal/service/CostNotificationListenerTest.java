package com.stockflow.notification.internal.service;

import com.stockflow.contracts.CostSheetDigestDue;
import com.stockflow.contracts.CostSheetsExpiring;
import com.stockflow.identity.api.SalesStaff;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.SalesAudiences;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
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

/**
 * Who is told what about the cost sheets, and in which words (B2.6; KE-HOACH 3.2c, 3.6): the expiring sheets and the
 * daily digest. A pricing request's costing has its own notices ({@code PricingRequestNotificationListenerTest}).
 */
class CostNotificationListenerTest {

    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final LocalDate DAY = LocalDate.of(2026, 12, 15);

    private final SalesAudiences audiences = mock(SalesAudiences.class);
    private final StaffDirectory staff = mock(StaffDirectory.class);
    private final SalesStaff salesStaff = mock(SalesStaff.class);
    private final Inbox inbox = mock(Inbox.class);
    private final CostNotificationListener listener = new CostNotificationListener(staff,
            new SalesNotices(audiences, staff, salesStaff), inbox);

    private final UUID accountant = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();

    @BeforeEach
    void audiences() {
        when(staff.activeHolders(CostNotificationListener.ACCOUNTANT, null))
                .thenReturn(List.of(new StaffContact(accountant, "kt@example.com")));
        when(salesStaff.activeSalesManagers()).thenReturn(List.of(manager));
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
    @DisplayName("SOAT-CODE-3 #8: a title past its limit is cut with an ellipsis")
    void longTitleFits() {
        assertThat(CostNotificationListener.fit("x".repeat(500))).hasSize(InboxMessage.TITLE_MAX).endsWith("\u2026");
        assertThat(CostNotificationListener.fit("short")).isEqualTo("short");
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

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
