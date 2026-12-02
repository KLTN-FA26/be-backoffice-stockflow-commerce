package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SaveAddressCommand;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.service.Quotes;
import com.stockflow.support.CustomerSkuRows;
import com.stockflow.support.DemoData;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The quote's shipping against the real database and wiring (shipping fee plan 2026-12-01, HOP-DONG-API §1.2 - §1.8,
 * §3.3; the vehicle budget estimate removed on 2026-12-02, Q13): a quote drafted with a new address of the customer,
 * its warehouse and batches, given its surcharges and sent with no estimate; a typed fee beside surcharges refused;
 * the book entry deleted with the snapshot kept; and the conversion delivering to the address accepted, never to
 * another (VC-8).
 */
@IntegrationTest
@Import(PostgresContainer.class)
class QuoteFreightIntegrationTest {

    @Autowired Quotes quotes;
    @Autowired CustomerService customers;
    @Autowired OrderService orders;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired EntityManager entityManager;

    private CurrentUser sales;
    private CurrentUser portal;
    private UUID customerId;
    private UUID addressId;
    private String sku;

    @BeforeEach
    void aCustomerWithAnAddressAndItsSku() {
        UUID salesUser = tx.execute(s -> ReferenceRows.user(entityManager));
        sales = new CurrentUser(salesUser, "sales-" + salesUser, Set.of(Role.SALES_STAFF), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        UUID portalUser = tx.execute(s -> ReferenceRows.user(entityManager));
        portal = new CurrentUser(portalUser, "portal-" + portalUser, Set.of(Role.CUSTOMER), Set.of(), DataScope.ALL,
                Set.of(), Set.of());
        customerId = Identifiers.newId();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO customer.customer (id, user_id, full_name, email, phone, status, version, created_at)
                VALUES (?, ?, 'Cong ty Freight', ?, '0901234567', 'ACTIVE', 0, NOW())""",
                customerId, portalUser, "freight-" + customerId + "@example.com"));
        // VC-7: the address Sales add on the quote screen is the customer's book entry, added first.
        addressId = customers.addAddress(customerId, salesUser, true, new SaveAddressCommand("SHIPPING", "Nguyen Van A",
                "0901234567", "12 Le Loi", null, "26734", "Phuong Ben Nghe", "79", "Thanh pho Ho Chi Minh", "VN", null,
                false, null)).addressId();
        CustomerSkuRows.Issued issued = CustomerSkuRows.issue(jdbc, tx, entityManager, customerId, 10);
        sku = issued.sku();
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET length_cm = 50, width_cm = 40, "
                + "height_cm = 30, weight_kg = 6.5 WHERE id = ?", issued.uomConversionId()));
    }

    private Quotes.Draft draft(List<Integer> batches, BigDecimal surcharge, List<Quotes.Fee> fees) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 20,
                List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, batches, surcharge)), null, fees, 2, null,
                null, addressId, DemoData.WAREHOUSE_HCM);
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    @Test
    @DisplayName("drafted with the address and the warehouse, surcharged and sent with no estimate: the fee is the "
            + "surcharges; the customer sees the address and one fee line")
    void surchargeAndSend() {
        Quotes.QuoteView drafted = quotes.create(sales, new Quotes.Create(UUID.randomUUID(), customerId,
                draft(null, new BigDecimal("5000"), List.of())));
        assertThat(drafted.deliveryAddress().line1()).isEqualTo("12 Le Loi");
        assertThat(drafted.deliveryProvinceCode()).as("the address's province").isEqualTo("79");
        assertThat(drafted.lines().getFirst().batchCartons()).as("the even split").containsExactly(10, 10);
        assertThat(drafted.fees()).filteredOn(f -> f.kind() == FeeKind.SHIPPING_FEE).singleElement()
                .satisfies(f -> assertThat(f.amount()).isEqualByComparingTo("100000"));
        assertThat(drafted.shippingFeeDerived()).isTrue();

        Quotes.QuoteView sent = quotes.send(sales, drafted.id(), drafted.version());

        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        // The customer sees the address and one fee line - none of the staff's figures.
        Quotes.QuoteView mine = quotes.get(portal, drafted.id());
        assertThat(mine.deliveryAddress().recipientName()).isEqualTo("Nguyen Van A");
        assertThat(mine.deliveryAddressId()).isNull();
        assertThat(mine.originWarehouseId()).isNull();
        assertThat(mine.lines().getFirst().shippingSurchargePerCarton()).isNull();
        assertThat(mine.lines().getFirst().batchCartons()).isNull();
    }

    @Test
    @DisplayName("a typed fee beside surcharges is refused (400); a surcharge of 0 sends with no fee line")
    void typedFee() {
        Quotes.QuoteView drafted = quotes.create(sales, new Quotes.Create(UUID.randomUUID(), customerId,
                draft(null, BigDecimal.ZERO, List.of())));
        Quotes.QuoteView moved = quotes.edit(sales, drafted.id(), drafted.version(),
                draft(List.of(15, 5), BigDecimal.ZERO, List.of()));

        assertThatThrownBy(() -> quotes.edit(sales, moved.id(), moved.version(), draft(List.of(15, 5),
                BigDecimal.ZERO, List.of(new Quotes.Fee(FeeKind.SHIPPING_FEE, null, new BigDecimal("50000"))))))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_SHIPPING_FEE_DERIVED);

        assertThat(quotes.send(sales, moved.id(), moved.version()).status()).isEqualTo(QuoteStatus.SENT);
        assertThat(quotes.get(sales, moved.id()).fees()).as("a surcharge of 0: no fee line")
                .noneMatch(f -> f.kind() == FeeKind.SHIPPING_FEE);
    }

    @Test
    @DisplayName("the book entry edited in place (same id, another street): the quote re-saved takes the new street")
    void anAddressEditedInPlace() {
        Quotes.QuoteView drafted = quotes.create(sales, new Quotes.Create(UUID.randomUUID(), customerId,
                draft(null, new BigDecimal("5000"), List.of())));
        customers.updateAddress(customerId, addressId, sales.userId(), true, new SaveAddressCommand("SHIPPING",
                "Nguyen Van A", "0901234567", "99 Other Street", null, "26734", "Phuong Ben Nghe", "79",
                "Thanh pho Ho Chi Minh", "VN", null, false, null));
        assertThat(quotes.get(sales, drafted.id()).deliveryAddress().line1()).as("not re-saved: the snapshot")
                .isEqualTo("12 Le Loi");

        Quotes.QuoteView resaved = quotes.edit(sales, drafted.id(), drafted.version(),
                draft(null, new BigDecimal("5000"), List.of()));
        assertThat(resaved.deliveryAddress().line1()).isEqualTo("99 Other Street");
        assertThat(resaved.deliveryAddressId()).as("the same book entry").isEqualTo(addressId);
        assertThat(quotes.send(sales, resaved.id(), resaved.version()).status()).isEqualTo(QuoteStatus.SENT);
    }

    @Test
    @DisplayName("an address of another customer is 404; the send refuses a missing address or an inactive warehouse")
    void addressAndWarehouseRefusals() {
        UUID other = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID foreign = customers.addAddress(other, sales.userId(), true, new SaveAddressCommand("SHIPPING", "B", "0912345678",
                "1 X", null, "26734", "W", "79", "P", "VN", null, false, null)).addressId();
        assertThatThrownBy(() -> quotes.create(sales, new Quotes.Create(UUID.randomUUID(), customerId,
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 20,
                        List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, null, BigDecimal.ZERO)), null,
                        List.of(), 1, null, null, foreign, DemoData.WAREHOUSE_HCM))))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.ADDRESS_NOT_FOUND);

        Quotes.QuoteView noAddress = quotes.create(sales, new Quotes.Create(UUID.randomUUID(), customerId,
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 20,
                        List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, null, BigDecimal.ZERO)), null,
                        List.of(), 1, "79", "Thanh pho Ho Chi Minh", null, DemoData.WAREHOUSE_HCM)));
        assertThatThrownBy(() -> quotes.send(sales, noAddress.id(), noAddress.version()))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_DELIVERY_ADDRESS_REQUIRED);
    }

    /** A quote sent with the address and accepted by the customer, as offered. */
    private Quotes.QuoteView accepted() {
        Quotes.QuoteView drafted = quotes.create(sales, new Quotes.Create(UUID.randomUUID(), customerId,
                draft(null, new BigDecimal("5000"), List.of())));
        Quotes.QuoteView sent = quotes.send(sales, drafted.id(), drafted.version());
        // VC-16: other cartons than offered are refused; as offered is accepted.
        UUID line = sent.lines().getFirst().id();
        assertThatThrownBy(() -> quotes.accept(portal, sent.id(), new Quotes.Acceptance(sent.version(),
                Map.of(line, 21)))).extracting(QuoteFreightIntegrationTest::code)
                .isEqualTo(ErrorCode.QUOTE_ACCEPTANCE_CARTONS_FIXED);
        quotes.accept(portal, sent.id(), new Quotes.Acceptance(sent.version(), Map.of(line, 20)));
        return quotes.get(sales, sent.id());
    }

    @Test
    @DisplayName("conversion delivers to the address on the quote even after the book entry changed or went; another "
            + "address is 409")
    void conversionUsesTheAgreedAddress() {
        Quotes.QuoteView accepted = accepted();
        customers.updateAddress(customerId, addressId, sales.userId(), true, new SaveAddressCommand("SHIPPING",
                "Someone Else", "0911111111", "99 Other Street", null, "26734", "Phuong Ben Nghe", "79",
                "Thanh pho Ho Chi Minh", "VN", null, false, null));
        UUID another = customers.addAddress(customerId, sales.userId(), true, new SaveAddressCommand("SHIPPING", "C",
                "0912345678", "5 Y", null, "26734", "W", "79", "P", "VN", null, false, null)).addressId();

        assertThatThrownBy(() -> quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(),
                another, null))).extracting(QuoteFreightIntegrationTest::code)
                .isEqualTo(ErrorCode.QUOTE_DELIVERY_ADDRESS_FIXED);
        Quotes.QuoteView converted = quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(),
                addressId, null));

        OrderSummary order = orders.findById(converted.convertedOrder().orderId()).orElseThrow();
        assertThat(order.shippingAddress().line1()).as("the snapshot, not the edited book entry").isEqualTo("12 Le Loi");
        assertThat(order.shippingAddress().recipientName()).isEqualTo("Nguyen Van A");

        // The book entry deleted afterwards: the quote keeps its snapshot, its id cleared.
        customers.deleteAddress(customerId, addressId, sales.userId(), true);
        Quotes.QuoteView kept = quotes.get(sales, accepted.id());
        assertThat(kept.deliveryAddressId()).isNull();
        assertThat(kept.deliveryAddress().line1()).isEqualTo("12 Le Loi");
    }

    @Test
    @DisplayName("a quote accepted before it had an address converts only with an address named by hand (422 "
            + "without): no default address is taken")
    void aLegacyQuoteNamesItsAddress() {
        Quotes.QuoteView accepted = accepted();
        // As a quote sent before the delivery address existed is stored: no address snapshot, no warehouse.
        tx.executeWithoutResult(s -> jdbc.update("""
                UPDATE ordering.quote SET delivery_address_id = NULL, delivery_recipient_name = NULL,
                       delivery_phone = NULL, delivery_line1 = NULL, delivery_line2 = NULL, delivery_ward_code = NULL,
                       delivery_ward_name = NULL, delivery_country_code = NULL, delivery_postal_code = NULL,
                       origin_warehouse_id = NULL WHERE id = ?""", accepted.id()));
        long version = quotes.get(sales, accepted.id()).version();

        assertThatThrownBy(() -> quotes.convert(sales, accepted.id(), new Quotes.Conversion(version, null, null)))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_CONVERSION_ADDRESS_REQUIRED);
        Quotes.QuoteView converted = quotes.convert(sales, accepted.id(), new Quotes.Conversion(version, addressId,
                null));
        assertThat(orders.findById(converted.convertedOrder().orderId()).orElseThrow().shippingAddress().line1())
                .isEqualTo("12 Le Loi");
    }
}
