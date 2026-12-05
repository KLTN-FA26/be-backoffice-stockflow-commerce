package com.stockflow.invoicing;

import com.stockflow.invoicing.internal.domain.EInvoice;
import com.stockflow.invoicing.internal.domain.EInvoiceQueries;
import com.stockflow.invoicing.internal.domain.EInvoiceStatus;
import com.stockflow.invoicing.internal.domain.EInvoiceType;
import com.stockflow.invoicing.internal.service.EInvoiceQueryService;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.SqlLog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Owner decision SORT-COL-0303 for the e-invoice list (WF-05): the invoice changed last first, under every filter of the
 * screen. It was "what still has to be issued first, the nearest deadline first", which put the invoice just issued,
 * corrected or marked under every draft. The {@code ORDER BY} each filter really sends to the database is read
 * ({@link SqlLog}); the order as the rows fall, and the SQL updates that stamp a row, are checked where an invoice
 * exists ({@code Wf05DeliveryCorrectionIntegrationTest}).
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class InvoicingListsDefaultOrderIntegrationTest {

    @Autowired EInvoiceQueryService queries;

    @Test
    @DisplayName("GET /einvoices: changed last first with no filter, by status, by type, to issue, overdue, issued late, "
            + "by issue date, and held to the customers the reader acts for (Khách tôi phụ trách)")
    void everyFilterKeepsTheOrder() {
        Instant now = Instant.now();
        List<EInvoiceQueries.Filter> filters = List.of(
                new EInvoiceQueries.Filter(null, null, null, null, null, null, null),
                new EInvoiceQueries.Filter(EInvoiceStatus.DRAFT, null, null, null, null, null, null),
                new EInvoiceQueries.Filter(EInvoiceStatus.REJECTED, null, null, null, null, null, null),
                new EInvoiceQueries.Filter(EInvoiceStatus.ISSUED, null, null, null, null, null, null),
                new EInvoiceQueries.Filter(null, EInvoiceType.ADJUSTMENT, null, null, null, null, null),
                new EInvoiceQueries.Filter(null, null, null, null, null, null, now),
                new EInvoiceQueries.Filter(null, null, null, null, null, null, null, EInvoice.Warning.ISSUED_LATE),
                new EInvoiceQueries.Filter(null, null, null, DemoData.CUSTOMER_ID, LocalDate.now().minusYears(1),
                        LocalDate.now(), null),
                new EInvoiceQueries.Filter(null, null, null, null, null, null, null).within(Set.of(DemoData.CUSTOMER_ID)),
                new EInvoiceQueries.Filter(EInvoiceStatus.DRAFT, null, null, null, null, null, now)
                        .within(Set.of(DemoData.CUSTOMER_ID)));
        for (EInvoiceQueries.Filter filter : filters) {
            SqlLog.assertUpdatedFirst("invoicing.einvoice", () -> queries.list(filter, 0, 20));
        }
    }
}
