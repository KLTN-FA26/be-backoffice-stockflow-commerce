package com.stockflow.payment.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.export.ExportFile;
import com.stockflow.common.export.ExportLabels;
import com.stockflow.common.export.XlsxTable;
import com.stockflow.common.export.XlsxTable.Column;
import com.stockflow.common.export.XlsxTable.Kind;
import com.stockflow.common.i18n.Messages;
import com.stockflow.customer.api.CustomerSummaries;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.payment.internal.domain.BankLedger;
import com.stockflow.payment.internal.domain.BankLedgerEntry;
import com.stockflow.payment.internal.domain.BankTransfer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The bank ledger of a period as an Excel file, for the Accountant to keep or take into the accounting software (owner
 * decision 2026-12-05). The rows are the screen's - the same {@link BankLedgerService#ledger} - written oldest first, the
 * way a ledger reads, between a line for the opening balance and a line for the closing one; money is a number, never
 * text, so sums and filters work in Excel.
 *
 * <p>A period without an opening balance still exports: the opening and closing lines and every running balance are
 * empty, as on the screen.</p>
 */
@Service
@Transactional(readOnly = true)
public class BankLedgerExportService {

    /** One line of the file: a transaction, or the opening or closing balance. */
    private record Line(Instant at, String sepayId, String content, String bank, String reference, String document,
                        BigDecimal in, BigDecimal out, BigDecimal balance, String match) {
    }

    private final BankLedgerService ledgers;
    private final CustomerSummaries customers;
    private final Messages messages;
    private final Clock clock;

    BankLedgerExportService(BankLedgerService ledgers, CustomerSummaries customers, Messages messages, Clock clock) {
        this.ledgers = ledgers;
        this.customers = customers;
        this.messages = messages;
        this.clock = clock;
    }

    /**
     * @throws com.stockflow.common.error.BusinessException the ledger's refusals: {@code VALIDATION_FAILED} for a bad or
     *                           too long period, or more than {@value BankLedgerService#MAX_ROWS} transactions
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @Auditable(action = AuditAction.EXPORT, resourceType = "bank-ledger", details = "{from: #from, to: #to}")
    public ExportFile export(LocalDate from, LocalDate to) {
        BankLedgerService.LedgerView view = ledgers.ledger(from, to);
        BankLedger ledger = view.ledger();
        Set<UUID> customerIds = ledger.rowsOldestFirst().stream().map(row -> row.entry().customerId())
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, CustomerSummary> customer = customers.summariesOf(customerIds);

        List<Line> lines = new ArrayList<>();
        lines.add(new Line(null, null, label("line.opening", "Opening balance"), null, null, null, null, null,
                ledger.opening() == null ? null : ledger.opening().balance(), null));
        for (BankLedger.Row row : ledger.rowsOldestFirst()) {
            BankLedgerEntry e = row.entry();
            boolean in = e.direction() == BankTransfer.Direction.IN;
            lines.add(new Line(e.transactionAt(), e.providerTransactionId(), e.content(), e.gateway(),
                    e.bankReference(), document(e, customer), in ? e.amount() : null, in ? null : e.amount(),
                    row.balance(), label("match." + e.match().name(), e.match().name())));
        }
        lines.add(new Line(null, null, label("line.closing", "Closing balance"), null, null, null, null, null,
                ledger.closing(), null));

        Instant now = clock.instant();
        String account = view.account().accountNumber();
        List<String> filter = new ArrayList<>();
        if (account != null) {
            filter.add(label("filter.account", "account {0}", account));
        }
        filter.add(label("filter.period", "from {0} to {1}", ExportLabels.day(from), ExportLabels.day(to)));
        List<String> titles = List.of(label("title", "Bank ledger"), ExportLabels.filterLine(messages, filter),
                ExportLabels.exportedAt(messages, now));
        List<Column<Line>> columns = List.of(
                new Column<>(label("column.time", "Time"), Kind.DATETIME, Line::at),
                new Column<>(label("column.sepay-id", "SePay ID"), Kind.TEXT, Line::sepayId),
                new Column<>(label("column.content", "Transfer content"), Kind.TEXT, Line::content),
                new Column<>(label("column.bank", "Bank"), Kind.TEXT, Line::bank),
                new Column<>(label("column.reference", "Bank reference"), Kind.TEXT, Line::reference),
                new Column<>(label("column.document", "Customer / document"), Kind.TEXT, Line::document),
                new Column<>(label("column.in", "In"), Kind.MONEY, Line::in),
                new Column<>(label("column.out", "Out"), Kind.MONEY, Line::out),
                new Column<>(label("column.balance", "Balance"), Kind.MONEY, Line::balance),
                new Column<>(label("column.match", "Match"), Kind.TEXT, Line::match));
        byte[] file = XlsxTable.write(label("sheet", "Bank ledger"), titles, columns, lines);
        return new ExportFile(ExportLabels.filename("bank-ledger", now), file);
    }

    /** The customer and the document the transaction was matched to, on one cell: "Customer · FT26111ABC". */
    private static String document(BankLedgerEntry e, Map<UUID, CustomerSummary> customer) {
        List<String> parts = new ArrayList<>();
        CustomerSummary summary = e.customerId() == null ? null : customer.get(e.customerId());
        if (summary != null) {
            parts.add(summary.fullName());
        }
        if (e.receiptReference() != null) {
            parts.add(e.receiptReference());
        }
        if (e.refundReference() != null) {
            parts.add(e.refundReference());
        }
        return parts.isEmpty() ? null : String.join(" · ", parts);
    }

    private String label(String key, String fallback, Object... arguments) {
        return messages.get("export.bank-ledger." + key, fallback, arguments);
    }
}
