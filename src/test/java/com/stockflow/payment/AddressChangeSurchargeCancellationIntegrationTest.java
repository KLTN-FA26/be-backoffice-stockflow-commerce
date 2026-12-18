package com.stockflow.payment;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.CancelOrderCommand;
import com.stockflow.order.api.CancellationFee;
import com.stockflow.order.api.CancellationFeeBearer;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.service.OrderOperations;
import com.stockflow.order.internal.service.ShippingAddressChanges;
import com.stockflow.payment.api.PaymentService;
import com.stockflow.payment.internal.domain.OrderSettlement;
import com.stockflow.payment.internal.service.RefundService;
import com.stockflow.support.ChatRows;
import com.stockflow.support.ConfirmedOrders;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.support.VatOfTheDay;
import com.stockflow.support.WithCurrentUser;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HOP-DONG-API-2 §C3.3 (§C3.1, §I (b)): a signed order whose delivery address changed with a surcharge is cancelled as a
 * whole before any label - no trip to the new address was made. The surcharge's fee item follows the shipping fee
 * line, which a cancellation stops collecting: CANCELLED when unpaid, so it is owed nowhere (receivables, credit
 * exposure); what was paid on it is in the cancellation's collected money and refundable. Nothing is invoiced.
 *
 * <p>The order is paid in full on signing (the fixture's plan), so what the plan collected is the order's total.</p>
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class AddressChangeSurchargeCancellationIntegrationTest {

    private static final long PRICE = 2_000;

    @Autowired com.stockflow.order.internal.service.ShippingAddressChanges addressChanges;
    @Autowired OrderService orders;
    @Autowired OrderOperations operations;
    @Autowired CustomerService customers;
    @Autowired PaymentService payments;
    @Autowired RefundService refunds;
    @Autowired ApplicationContext context;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;

    private ConfirmedOrders confirmedOrders;
    private UUID customer;
    private CustomerSkuRows.Issued sku;

    @BeforeEach
    void aCustomerWithCredit() {
        confirmedOrders = new ConfirmedOrders(context);
        customer = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID accountant = confirmedOrders.accountant();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.credit_profile (id, customer_id, credit_limit, credit_term_days, approved_by,
                                                     approved_at)
                VALUES (?, ?, 10000000000, 30, ?, NOW())""", Identifiers.newId(), customer, accountant));
        sku = CustomerSkuRows.issue(jdbc, tx, entityManager, customer, 50, "STANDARD", true);
    }

    /** A CONFIRMED order, paid in full on signing, its address changed with a surcharge of 1 000 000 before VAT. */
    private ConfirmedOrders.Confirmed surcharged() {
        ConfirmedOrders.Confirmed order = confirmedOrders.confirmed(customer,
                ConfirmedOrders.Line.cartons(sku, 2, PRICE));
        CurrentUser sales = confirmedOrders.sales();
        UUID address = customers.addAddress(customer, sales.userId(), true, new SaveAddressCommand("SHIPPING", "Kho B",
                "0907654321", "9 Hai Ba Trung", null, "26737", "Da Kao", "79", "Ho Chi Minh", "VN", null, false,
                null)).addressId();
        UUID consent = ChatRows.message(jdbc, tx, customer, order.orderId(), "CUSTOMER");
        WithCurrentUser.call(sales, DataScope.ALL, () -> operations.changeShippingAddress(sales, order.orderId(),
                new ShippingAddressChanges.AddressChange(address, "Khach doi kho nhan", null, consent)));
        // Owner decision 18/12/2026: the surcharge is the Accountant's, entered after the change.
        UUID change = jdbc.queryForObject("SELECT id FROM ordering.order_address_change WHERE order_id = ? "
                + "ORDER BY changed_at DESC, id DESC LIMIT 1", UUID.class, order.orderId());
        WithCurrentUser.call(sales, DataScope.ALL, () -> addressChanges.enterSurcharge(order.orderId(), change,
                BigDecimal.valueOf(1_000_000), sales.userId()));
        return order;
    }

    private UUID feeItem(UUID orderId) {
        return jdbc.queryForObject("SELECT id FROM payment.installment WHERE order_id = ? AND milestone = "
                + "'ADDRESS_CHANGE_FEE'", UUID.class, orderId);
    }

    private String feeStatus(UUID orderId) {
        return jdbc.queryForObject("SELECT status FROM payment.installment WHERE id = ?", String.class,
                feeItem(orderId));
    }

    private void cancel(UUID orderId) {
        CurrentUser sales = confirmedOrders.sales();
        WithCurrentUser.run(sales, DataScope.ALL, () -> orders.cancel(orderId, new CancelOrderCommand(
                CancellationReasonCode.CUSTOMER_REQUEST, "agreed with the customer", null, sales.userId())));
    }

    private OrderSettlement settlementOf(UUID orderId) {
        RefundService.OrderRefundDetail refund = refunds.detail(orderId, null);
        assertThat(refund.settlements()).hasSize(1);
        return refund.settlements().getFirst();
    }

    private long invoicesOf(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice WHERE order_id = ?", Long.class, orderId);
    }

    @Test
    @DisplayName("unpaid: the fee item is CANCELLED, out of receivables and exposure; refundable = what the plan "
            + "collected; no e-invoice")
    void anUnpaidSurchargeIsCancelledWithTheOrder() {
        ConfirmedOrders.Confirmed order = surcharged();
        BigDecimal owed = BigDecimal.valueOf(1_000_000).add(VatOfTheDay.tax(1_000_000, VatOfTheDay.standard(jdbc)));
        assertThat(payments.creditPosition(customer).outstandingReceivables()).as("owed until the cancellation")
                .isEqualByComparingTo(owed);

        cancel(order.orderId());

        assertThat(orders.findById(order.orderId()).orElseThrow().status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(feeStatus(order.orderId())).isEqualTo("CANCELLED");
        assertThat(payments.creditPosition(customer).outstandingReceivables()).isEqualByComparingTo("0");
        OrderSettlement settlement = settlementOf(order.orderId());
        assertThat(settlement.collected()).isEqualByComparingTo(order.total());
        assertThat(settlement.refundable()).isEqualByComparingTo(order.total());
        assertThat(invoicesOf(order.orderId())).isZero();
    }

    @Test
    @DisplayName("partly paid: the fee item is CANCELLED and what was paid on it is collected and refundable")
    void aPartlyPaidSurchargeIsRefunded() {
        ConfirmedOrders.Confirmed order = surcharged();
        confirmedOrders.pay(customer, feeItem(order.orderId()), BigDecimal.valueOf(300_000));

        cancel(order.orderId());

        assertThat(feeStatus(order.orderId())).isEqualTo("CANCELLED");
        OrderSettlement settlement = settlementOf(order.orderId());
        BigDecimal collected = order.total().add(BigDecimal.valueOf(300_000));
        assertThat(settlement.collected()).isEqualByComparingTo(collected);
        assertThat(settlement.refundable()).isEqualByComparingTo(collected);
        assertThat(invoicesOf(order.orderId())).isZero();
    }

    // ---- a PAID surcharge and an agreed fee: who bears it (D46, D50) -------------------------------------------------

    /** The agreed fee of these tests: below what the plan collected, so the contrast is only who bears it. */
    private static final BigDecimal AGREED_FEE = BigDecimal.valueOf(150_000);

    /**
     * {@link #surcharged()} with the surcharge paid in full, after mass printing (17 BR-11: only then is a fee kept;
     * {@code printing_started_at} written by SQL as {@code CancellationRefundIntegrationTest} writes it), then cancelled
     * with {@link #AGREED_FEE} borne by {@code bearer}. Returns what the plan and the surcharge collected.
     */
    private BigDecimal paidSurchargeCancelledWithFeeBorneBy(ConfirmedOrders.Confirmed order,
                                                            CancellationFeeBearer bearer) {
        BigDecimal surcharge = BigDecimal.valueOf(1_000_000).add(VatOfTheDay.tax(1_000_000,
                VatOfTheDay.standard(jdbc)));
        confirmedOrders.pay(customer, feeItem(order.orderId()), surcharge);
        assertThat(feeStatus(order.orderId())).isEqualTo("PAID");
        tx.executeWithoutResult(s -> jdbc.update(
                "UPDATE ordering.customer_order SET printing_started_at = NOW() WHERE id = ?", order.orderId()));
        CurrentUser sales = confirmedOrders.sales();
        WithCurrentUser.run(sales, DataScope.ALL, () -> orders.cancel(order.orderId(), new CancelOrderCommand(
                CancellationReasonCode.CUSTOMER_REQUEST, "agreed with the customer", null, sales.userId(),
                new CancellationFee(AGREED_FEE, "Cups printed to the customer's design", "printed before the "
                        + "cancellation", bearer))));
        assertThat(feeStatus(order.orderId())).as("a paid surcharge stays PAID: its money is in the collected")
                .isEqualTo("PAID");
        return order.total().add(surcharge);
    }

    private long cancellationFeeItemsOf(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM payment.installment WHERE order_id = ? AND milestone = "
                + "'CANCELLATION_FEE'", Long.class, orderId);
    }

    @Test
    @DisplayName("PAID surcharge, agreed fee borne by COMPANY: the customer is charged nothing - the whole surcharge "
            + "paid is refundable with the rest, no fee item; the fee is the company's cost")
    void aPaidSurchargeIsRefundedWholeWhenTheCompanyBearsTheFee() {
        ConfirmedOrders.Confirmed order = surcharged();

        BigDecimal collected = paidSurchargeCancelledWithFeeBorneBy(order, CancellationFeeBearer.COMPANY);

        OrderSettlement settlement = settlementOf(order.orderId());
        assertThat(settlement.collected()).isEqualByComparingTo(collected);
        assertThat(settlement.fee()).as("charged to the customer").isEqualByComparingTo("0");
        assertThat(settlement.feeCovered()).isEqualByComparingTo("0");
        assertThat(settlement.feeOwed()).isEqualByComparingTo("0");
        assertThat(settlement.refundable()).as("the surcharge paid included, all of it")
                .isEqualByComparingTo(collected);
        assertThat(settlement.feeItemId()).isNull();
        assertThat(settlement.feeBearer()).isEqualTo(com.stockflow.payment.api.FeeBearer.COMPANY);
        assertThat(settlement.companyFee()).as("the company's cost").isEqualByComparingTo(AGREED_FEE);
        assertThat(cancellationFeeItemsOf(order.orderId())).as("nothing owed by the customer").isZero();
        assertThat(payments.creditPosition(customer).outstandingReceivables()).isEqualByComparingTo("0");
        assertThat(invoicesOf(order.orderId())).isZero();
    }

    @Test
    @DisplayName("PAID surcharge, the same fee borne by CUSTOMER: the fee is covered from what was collected, the "
            + "surcharge's money included, and only the rest is refundable")
    void aPaidSurchargePaysTheFeeWhenTheCustomerBearsIt() {
        ConfirmedOrders.Confirmed order = surcharged();

        BigDecimal collected = paidSurchargeCancelledWithFeeBorneBy(order, CancellationFeeBearer.CUSTOMER);

        OrderSettlement settlement = settlementOf(order.orderId());
        assertThat(settlement.collected()).isEqualByComparingTo(collected);
        assertThat(settlement.fee()).isEqualByComparingTo(AGREED_FEE);
        assertThat(settlement.feeCovered()).isEqualByComparingTo(AGREED_FEE);
        assertThat(settlement.feeOwed()).isEqualByComparingTo("0");
        assertThat(settlement.refundable()).isEqualByComparingTo(collected.subtract(AGREED_FEE));
        assertThat(settlement.feeBearer()).isEqualTo(com.stockflow.payment.api.FeeBearer.CUSTOMER);
        assertThat(settlement.companyFee()).isEqualByComparingTo("0");
        assertThat(cancellationFeeItemsOf(order.orderId())).as("covered, so no fee item").isZero();
    }
}
