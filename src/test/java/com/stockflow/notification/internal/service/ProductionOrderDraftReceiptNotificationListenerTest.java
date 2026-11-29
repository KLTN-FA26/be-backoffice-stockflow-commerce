package com.stockflow.notification.internal.service;

import com.stockflow.contracts.ProductionOrderStopRefusedByDraftReceipts;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UNH-DRAFT-RCPT: the warehouse that receives the production order is told which draft receipts to cancel. */
class ProductionOrderDraftReceiptNotificationListenerTest {

    private static final UUID WAREHOUSE = UUID.randomUUID();

    private final StaffDirectory staff = mock(StaffDirectory.class);
    private final Inbox inbox = mock(Inbox.class);
    private final ProductionOrderDraftReceiptNotificationListener listener =
            new ProductionOrderDraftReceiptNotificationListener(staff, inbox);

    @Test
    @DisplayName("those who confirm or cancel goods receipts at the receiving warehouse are told the receipts' numbers")
    void theWarehouseIsToldWhichReceiptsToCancel() {
        UUID clerk = UUID.randomUUID();
        when(staff.activeHolders("procurement-goods-receipts:UPDATE", WAREHOUSE))
                .thenReturn(List.of(new StaffContact(clerk, "kho@example.test")));
        UUID production = UUID.randomUUID();

        listener.on(new ProductionOrderStopRefusedByDraftReceipts(production, "PRD-20261129-0001", "cancelled",
                List.of("PNK-20261129-0001", "PNK-20261129-0002"), WAREHOUSE, Instant.parse("2026-11-29T03:00:00Z")));

        ArgumentCaptor<InboxMessage> message = ArgumentCaptor.forClass(InboxMessage.class);
        verify(inbox).post(eq(List.of(clerk)), message.capture());
        assertThat(message.getValue().body()).contains("PRD-20261129-0001", "PNK-20261129-0001, PNK-20261129-0002");
        assertThat(message.getValue().dedupeKey()).startsWith("production-order:" + production + ":draft-receipts:");
    }
}
