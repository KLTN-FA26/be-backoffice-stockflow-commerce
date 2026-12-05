package com.stockflow.notification.internal.service;

import com.stockflow.contracts.InstallmentReminderDue;
import com.stockflow.notification.api.CustomerDirectory;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.UUID;

import static com.stockflow.notification.internal.service.EmailFixtures.properties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The packing reminder (review of PR #646): every customer is still told to pay to ship, in the words it had before the
 * deliver-before-payment grant existed; only an installment a live grant lifts is told the goods may leave first.
 */
class InstallmentReminderNotificationListenerTest {

    private final CustomerDirectory customers = mock(CustomerDirectory.class);
    private final Inbox inbox = mock(Inbox.class);
    private final CustomerEmailComposer composer = new CustomerEmailComposer(properties());
    private final InstallmentReminderNotificationListener listener = new InstallmentReminderNotificationListener(
            customers, inbox, mock(SalesNotices.class), composer, mock(CustomerEmailDelivery.class), "");

    @Test
    void theOriginalWordingStaysForEveryCustomerWithoutAGrant() {
        for (Locale locale : new Locale[] {Locale.ROOT, Locale.forLanguageTag("vi")}) {
            ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", locale);
            boolean vi = locale.getLanguage().equals("vi");
            assertThat(texts.getString("inbox.installment.packing.body"))
                    .isEqualTo(vi ? "Hàng lô %s đã sẵn sàng, thanh toán để giao. %s"
                            : "The goods of batch %s are ready; pay to ship. %s");
            assertThat(texts.getString("inbox.installment.packing.unbatched"))
                    .isEqualTo(vi ? "Hàng đã sẵn sàng, thanh toán để giao. %s" : "Your goods are ready; pay to ship. %s");
            assertThat(texts.getString("inbox.packing.payment-due.body")).isEqualTo(vi
                    ? "Shipment %s của đơn %s đã kiểm thùng và dán nhãn, nhưng các đợt thanh toán trước giao "
                    + "(BEFORE_DELIVERY) còn %s chưa thu. Bàn giao bị chặn tới khi thu đủ."
                    : "Shipment %s of order %s is checked and labelled, but %s of the installments due before delivery "
                    + "is still unpaid. The handover is blocked until it is paid.");
        }
    }

    @Test
    void onlyAGrantedInstallmentIsToldItMayLeaveBeforePayment() {
        UUID customer = UUID.randomUUID();
        when(customers.portalAccount(customer)).thenReturn(Optional.of(UUID.randomUUID()));
        ResourceBundle texts = composer.bundle();

        listener.on(packing(customer, null));
        listener.on(packing(customer, true));

        var told = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox, org.mockito.Mockito.times(2)).post(anyCollection(), told.capture());
        String inner = texts.getString("inbox.installment.reminder.body").formatted("HD-1", 1,
                CustomerEmailComposer.money(BigDecimal.TEN, "VND"));
        assertThat(told.getAllValues().get(0).body())
                .isEqualTo(texts.getString("inbox.installment.packing.body").formatted(2, inner));
        assertThat(told.getAllValues().get(1).body())
                .isEqualTo(texts.getString("inbox.installment.packing.body.granted").formatted(2, inner));
    }

    private static InstallmentReminderDue packing(UUID customer, Boolean granted) {
        return new InstallmentReminderDue(UUID.randomUUID(), UUID.randomUUID(), customer, "HD-1", 1,
                LocalDate.of(2026, 12, 5), "PACKING", BigDecimal.TEN, "VND", UUID.randomUUID() + ":1", 2, false,
                granted);
    }
}
