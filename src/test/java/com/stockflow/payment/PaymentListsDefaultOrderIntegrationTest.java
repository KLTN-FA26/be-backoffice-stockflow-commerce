package com.stockflow.payment;

import com.stockflow.common.security.DataScope;
import com.stockflow.payment.internal.service.BankTransactionService;
import com.stockflow.payment.internal.service.CreditRequestService;
import com.stockflow.payment.internal.service.InstallmentService;
import com.stockflow.payment.internal.service.PaymentReceiptService;
import com.stockflow.payment.internal.service.RefundService;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.SqlLog;
import com.stockflow.support.TestUsers;
import com.stockflow.support.WithCurrentUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.regex.Pattern;


/**
 * Owner decision SORT-COL-0303 for the payment module: every list with no sort asked for returns its rows by
 * {@code coalesce(last_modified_at, created_at) DESC, id DESC} - installments (a payment schedule, SORT-FIFO-0303: it
 * was due date first), receipts, refund records, credit requests, bank transactions. The {@code ORDER BY} each really
 * sends to the database is read ({@link com.stockflow.support.SqlLog}); the rows' order is checked on installments and
 * receipts in {@code InstallmentReceiptIntegrationTest}. A sort the client asks for wins; the customer's own installments
 * keep their due-date order (SORT-KH-0303, {@code MyInstallmentsSortTest}).
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class PaymentListsDefaultOrderIntegrationTest {

    @Autowired InstallmentService installments;
    @Autowired PaymentReceiptService receipts;
    @Autowired RefundService refunds;
    @Autowired CreditRequestService creditRequests;
    @Autowired BankTransactionService bankTransactions;

    private static void asAdmin(Runnable call) {
        WithCurrentUser.run(TestUsers.admin(), DataScope.ALL, call);
    }

    @Test
    @DisplayName("GET /installments: changed last first; a sort the client asks for (dueDate) wins, and the customer's "
            + "own list keeps asking for it")
    void installmentList() {
        SqlLog.assertUpdatedFirst("payment.installment", () -> asAdmin(() -> installments.installments(null, null, null,
                null, null, null, null, 0, 20, null)));
        SqlLog.assertOrder("payment.installment", () -> asAdmin(() -> installments.installments(null, null, null, null,
                null, null, null, 0, 20, "dueDate,asc")), SqlLog.ascendingBy("due_date"));
    }

    @Test
    @DisplayName("GET /payment-receipts, /refunds/records, /credit-requests, bank transactions: changed last first")
    void otherLists() {
        SqlLog.assertUpdatedFirst("payment.payment_receipt", () -> asAdmin(() -> receipts.receipts(null, null, null, 0,
                20, null)));
        SqlLog.assertOrder("payment.payment_receipt", () -> asAdmin(() -> receipts.receipts(null, null, null, 0, 20,
                "amount,desc")), SqlLog.descendingBy("amount"));
        SqlLog.assertOrder("payment.refund_record", () -> asAdmin(() -> refunds.records(null, null, null, 0, 20)),
                Pattern.compile("coalesce\\(last_modified_at, created_at\\) desc, id desc"));
        SqlLog.assertUpdatedFirst("payment.credit_request", () -> asAdmin(() -> creditRequests.list(null, null, 0, 20)));
        SqlLog.assertUpdatedFirst("payment.bank_transaction", () -> asAdmin(() -> bankTransactions.list(null, null, null,
                0, 20)));
    }
}
