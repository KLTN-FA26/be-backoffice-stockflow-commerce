package com.stockflow.reporting.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.i18n.Messages;
import com.stockflow.customer.api.CustomerSummaries;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.QuoteMargins;
import com.stockflow.order.api.QuoteMargins.Basis;
import com.stockflow.product.api.PrintProductTypes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** SOAT-CODE-10 #5: the export counts what it would write and refuses above the limit before reading a single row. */
class MarginReportServiceTest {

    private final QuoteMargins margins = mock(QuoteMargins.class);
    private final MarginReportService service = new MarginReportService(margins, mock(CustomerSummaries.class),
            mock(IdentityService.class), mock(PrintProductTypes.class), mock(Messages.class),
            Clock.fixed(Instant.parse("2026-12-16T03:00:00Z"), ZoneOffset.UTC));
    private final MarginReportService.Query query = new MarginReportService.Query(Basis.ORDERS,
            LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 16), null, null, null, null, false);

    private void refused(QuoteMargins.Size size) {
        when(margins.size(any())).thenReturn(size);
        assertThatThrownBy(() -> service.export(query)).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.EXPORT_TOO_LARGE);
        verify(margins, never()).all(any(), anyInt());
    }

    @Test
    @DisplayName("50 000 sheet lines (49 999 goods lines and plates, plus the total) pass the check; one more is refused")
    void tooManyLines() {
        refused(new QuoteMargins.Size(10, 49_990, 10, 100));
    }

    @Test
    @DisplayName("More than 50 000 price breaks are refused too, before anything is read")
    void tooManyBreaks() {
        refused(new QuoteMargins.Size(10, 100, 0, 50_001));
    }
}
