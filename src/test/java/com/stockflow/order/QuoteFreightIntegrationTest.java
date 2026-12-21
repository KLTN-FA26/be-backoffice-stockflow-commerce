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
import com.stockflow.order.internal.service.QuoteShippingFeeEstimateService;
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
 * The quote side of the shipping fee against the real database and wiring (shipping fee plan 2026-12-01,
 * HOP-DONG-API §1.2 - §1.8, §3.3; since 2026-12-05 the fee by distance band x m3, no vehicle budget): a quote drafted
 * with a new address of the customer, its warehouse and batches, estimated, given its surcharges and sent - the
 * snapshot kept; a change of batches after the estimate refused as stale; a typed fee beside surcharges refused; the
 * book entry deleted with the snapshot kept; and the conversion delivering to the address accepted, never to another
 * (VC-8).
 */
@IntegrationTest
@Import(PostgresContainer.class)
class QuoteFreightIntegrationTest {

    @Autowired Quotes quotes;
    @Autowired QuoteShippingFeeEstimateService budgets;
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
        // B2.3: a cost to price the quote from, below every price these tests type.
        com.stockflow.support.CostSheetRows.cover(jdbc, tx, entityManager, sku);
        tx.executeWithoutResult(s -> jdbc.update("UPDATE inventory.uom_conversions SET length_cm = 50, width_cm = 40, "
                + "height_cm = 30, weight_kg = 6.5 WHERE id = ?", issued.uomConversionId()));
    }

    private Quotes.Draft draft(List<Integer> batches, BigDecimal surcharge, List<Quotes.Fee> fees) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 20,
                List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, batches, surcharge)), null, fees, 2, null,
                null, addressId, DemoData.WAREHOUSE_HCM);
    }

    private QuoteShippingFeeEstimateService.Request estimate(Quotes.QuoteView quote) {
        return new QuoteShippingFeeEstimateService.Request(quote.id(), null, quote.originWarehouseId(),
                quote.deliveryAddressId(), null, quote.plannedDeliveryBatches(), quote.lines().stream()
                .map(l -> new QuoteShippingFeeEstimateService.RequestLine(l.sku(), l.cartons(), l.batchCartons())).toList());
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    @Test
    @DisplayName("drafted with the address and the warehouse, estimated, surcharged and sent: the fee is the "
            + "surcharges, the SENT snapshot keeps the fee and the surcharges by distance, no vehicle budget")
    void estimateSurchargeAndSend() {
        Quotes.QuoteView drafted = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                draft(null, new BigDecimal("5000"), List.of())));
        assertThat(drafted.deliveryAddress().line1()).isEqualTo("12 Le Loi");
        assertThat(drafted.deliveryProvinceCode()).as("the address's province").isEqualTo("79");
        assertThat(drafted.lines().getFirst().batchCartons()).as("the even split").containsExactly(10, 10);
        assertThat(drafted.fees()).filteredOn(f -> f.kind() == FeeKind.SHIPPING_FEE).singleElement()
                .satisfies(f -> assertThat(f.amount()).isEqualByComparingTo("100000"));
        assertThat(drafted.shippingFeeDerived()).isTrue();
        // Never estimated: the send is refused, the quote stays a draft.
        assertThatThrownBy(() -> quotes.send(sales, drafted.id(), drafted.version())).extracting(
                QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE);

        var budget = budgets.estimate(sales, estimate(drafted));
        assertThat(budget.estimateId()).isNotNull();
        assertThat(budget.distanceFreight()).as("the fee by distance").isNotNull();
        Quotes.QuoteView before = quotes.get(sales, drafted.id());
        assertThat(before.freight().matchesOffer()).isTrue();
        assertThat(before.freight().fee()).isEqualByComparingTo("100000");

        Quotes.QuoteView sent = quotes.send(sales, drafted.id(), before.version());

        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        List<Map<String, Object>> snapshots = jdbc.queryForList("""
                SELECT method, shipping_fee, surcharges::text AS surcharges, budget, lines_fingerprint, status, route_kind
                  FROM ordering.quote_shipping_estimate WHERE quote_id = ? AND kind = 'SENT'""", drafted.id());
        assertThat(snapshots).singleElement().satisfies(row -> {
            assertThat(row.get("method")).isEqualTo("DISTANCE");
            assertThat((BigDecimal) row.get("shipping_fee")).isEqualByComparingTo("100000");
            assertThat((String) row.get("surcharges")).contains("\"surchargePerCarton\": 5000");
            assertThat(row.get("lines_fingerprint")).isEqualTo(budget.fingerprint());
            assertThat(row.get("status")).as("no vehicle budget").isNull();
            assertThat(row.get("budget")).isNull();
            assertThat(row.get("route_kind")).isNull();
        });
        // The snapshot never changes: a later estimate adds a row, the SENT one stays as it was.
        budgets.estimate(sales, estimate(sent));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ordering.quote_shipping_estimate WHERE quote_id = ? AND "
                + "kind = 'SENT'", Integer.class, drafted.id())).isEqualTo(1);

        // The customer sees the address and one fee line - none of the staff's figures.
        Quotes.QuoteView mine = quotes.get(portal, drafted.id());
        assertThat(mine.deliveryAddress().recipientName()).isEqualTo("Nguyen Van A");
        assertThat(mine.deliveryAddressId()).isNull();
        assertThat(mine.originWarehouseId()).isNull();
        assertThat(mine.freight()).isNull();
        assertThat(mine.lines().getFirst().shippingSurchargePerCarton()).isNull();
        assertThat(mine.lines().getFirst().batchCartons()).isNull();
    }

    @Test
    @DisplayName("stale: the batches changed after the estimate refuse the send (409) until estimated again; a typed "
            + "fee beside surcharges is refused (400)")
    void staleAndTypedFee() {
        Quotes.QuoteView drafted = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                draft(null, BigDecimal.ZERO, List.of())));
        budgets.estimate(sales, estimate(drafted));
        Quotes.QuoteView moved = quotes.edit(sales, drafted.id(), drafted.version(),
                draft(List.of(15, 5), BigDecimal.ZERO, List.of()));
        assertThat(moved.freight().matchesOffer()).isFalse();
        assertThatThrownBy(() -> quotes.send(sales, moved.id(), moved.version()))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE);

        assertThatThrownBy(() -> quotes.edit(sales, moved.id(), moved.version(), draft(List.of(15, 5),
                BigDecimal.ZERO, List.of(new Quotes.Fee(FeeKind.SHIPPING_FEE, null, new BigDecimal("50000"))))))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_SHIPPING_FEE_DERIVED);

        budgets.estimate(sales, estimate(moved));
        assertThat(quotes.send(sales, moved.id(), moved.version()).status()).isEqualTo(QuoteStatus.SENT);
        assertThat(quotes.get(sales, moved.id()).fees()).as("a surcharge of 0: no fee line")
                .noneMatch(f -> f.kind() == FeeKind.SHIPPING_FEE);
    }

    @Test
    @DisplayName("review fix 2026-12-01 (§1.8 v3): the book entry edited in place after the estimate (same id, another "
            + "street) - the quote re-saved takes the new street and its send is refused stale until estimated again; "
            + "an estimate of a quote not re-saved prices the snapshot it holds, which the send then matches")
    void anAddressEditedInPlace() {
        Quotes.QuoteView drafted = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                draft(null, new BigDecimal("5000"), List.of())));
        budgets.estimate(sales, estimate(drafted));
        customers.updateAddress(customerId, addressId, sales.userId(), true, new SaveAddressCommand("SHIPPING",
                "Nguyen Van A", "0901234567", "99 Other Street", null, "26734", "Phuong Ben Nghe", "79",
                "Thanh pho Ho Chi Minh", "VN", null, false, null));

        // Not re-saved: the quote still holds 12 Le Loi, and an estimate now prices that - not the book's new street.
        var ofSnapshot = budgets.estimate(sales, estimate(drafted));
        assertThat(quotes.get(sales, drafted.id()).freight().matchesOffer()).isTrue();

        // Re-saved: the snapshot is read again from the book (99 Other Street), so the budget of 12 Le Loi is stale.
        Quotes.QuoteView resaved = quotes.edit(sales, drafted.id(), drafted.version(),
                draft(null, new BigDecimal("5000"), List.of()));
        assertThat(resaved.deliveryAddress().line1()).isEqualTo("99 Other Street");
        assertThat(resaved.deliveryAddressId()).as("the same book entry").isEqualTo(addressId);
        assertThat(resaved.freight().matchesOffer()).isFalse();
        assertThatThrownBy(() -> quotes.send(sales, resaved.id(), resaved.version()))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE);

        var ofNewStreet = budgets.estimate(sales, estimate(resaved));
        assertThat(ofNewStreet.fingerprint()).isNotEqualTo(ofSnapshot.fingerprint());
        Quotes.QuoteView sent = quotes.send(sales, resaved.id(), resaved.version());
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(jdbc.queryForObject("SELECT lines_fingerprint FROM ordering.quote_shipping_estimate WHERE "
                + "quote_id = ? AND kind = 'SENT'", String.class, sent.id())).isEqualTo(ofNewStreet.fingerprint());
    }

    @Test
    @DisplayName("an address of another customer is 404; the send refuses a missing address or an inactive warehouse")
    void addressAndWarehouseRefusals() {
        UUID other = tx.execute(s -> ReferenceRows.customer(entityManager));
        UUID foreign = customers.addAddress(other, sales.userId(), true, new SaveAddressCommand("SHIPPING", "B", "0912345678",
                "1 X", null, "26734", "W", "79", "P", "VN", null, false, null)).addressId();
        assertThatThrownBy(() -> quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 20,
                        List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, null, BigDecimal.ZERO)), null,
                        List.of(), 1, null, null, foreign, DemoData.WAREHOUSE_HCM))))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.ADDRESS_NOT_FOUND);

        Quotes.QuoteView noAddress = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 20,
                        List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, null, BigDecimal.ZERO)), null,
                        List.of(), 1, "79", "Thanh pho Ho Chi Minh", null, DemoData.WAREHOUSE_HCM)));
        assertThatThrownBy(() -> quotes.send(sales, noAddress.id(), noAddress.version()))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_DELIVERY_ADDRESS_REQUIRED);
    }

    /** A quote sent with the address and accepted by the customer, as offered. */
    private Quotes.QuoteView accepted() {
        Quotes.QuoteView drafted = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc, UUID.randomUUID(), customerId,
                draft(null, new BigDecimal("5000"), List.of())));
        budgets.estimate(sales, estimate(drafted));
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

    @Test
    @DisplayName("pricing plan sections 2 and 4: a carton surcharge with its reason makes the CARTON_SURCHARGE fee at "
            + "the line's VAT; a band chosen by hand prices the batches by distance; the customer reads both; the "
            + "order carries the surcharge and its fee")
    void cartonSurchargeAndDistanceFee() {
        Quotes.QuoteView drafted = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null,
                        List.of(new Quotes.Line(sku, 20, List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false,
                                null, new BigDecimal("5000"), null, null, new BigDecimal("2000"),
                                "  Double packing against damp ")), null, List.of(), 2, null, null, addressId,
                        DemoData.WAREHOUSE_HCM)));
        Quotes.LineView line = drafted.lines().getFirst();
        assertThat(line.cartonSurchargePerCarton()).isEqualByComparingTo("2000");
        assertThat(line.cartonSurchargeReason()).isEqualTo("Double packing against damp");
        assertThat(drafted.fees()).filteredOn(f -> f.kind() == FeeKind.CARTON_SURCHARGE).singleElement()
                .satisfies(f -> {
                    assertThat(f.sku()).isEqualTo(sku);
                    assertThat(f.amount()).isEqualByComparingTo("40000");
                    assertThat(f.taxRate()).isEqualByComparingTo(line.taxRate());
                    assertThat(f.reason()).isEqualTo("Double packing against damp");
                    assertThat(f.cartons()).isEqualTo(20);
                });

        var budget = budgets.estimate(sales, new QuoteShippingFeeEstimateService.Request(drafted.id(), null,
                drafted.originWarehouseId(), drafted.deliveryAddressId(), null, 2, drafted.lines().stream()
                .map(l -> new QuoteShippingFeeEstimateService.RequestLine(l.sku(), l.cartons(), l.batchCartons()))
                .toList(), "B"));
        assertThat(budget.distanceFreight().status()).isEqualTo("BAND_BY_HAND");
        assertThat(budget.distanceFreight().batches()).hasSize(2);
        assertThat(budget.distanceFreight().fee()).isPositive();

        Quotes.QuoteView sent = quotes.send(sales, drafted.id(), quotes.get(sales, drafted.id()).version());
        Quotes.QuoteView seen = quotes.get(portal, sent.id());
        assertThat(seen.lines().getFirst().cartonSurchargeReason()).isEqualTo("Double packing against damp");
        assertThat(seen.shippingFeeDetail()).isNotNull().satisfies(d -> {
            assertThat(d.sent()).isTrue();
            assertThat(d.status()).isEqualTo("BAND_BY_HAND");
            assertThat(d.bandCode()).isEqualTo("B");
            assertThat(d.distanceFee()).isEqualByComparingTo(budget.distanceFreight().fee());
            assertThat(d.shippingFee()).isEqualByComparingTo("100000");
        });

        quotes.accept(portal, sent.id(), new Quotes.Acceptance(seen.version(),
                Map.of(seen.lines().getFirst().id(), 20)));
        Quotes.QuoteView accepted = quotes.get(sales, sent.id());
        Quotes.QuoteView converted = quotes.convert(sales, accepted.id(), new Quotes.Conversion(accepted.version(),
                addressId, null));
        UUID orderId = converted.convertedOrder().orderId();
        assertThat(jdbc.queryForMap("SELECT carton_surcharge_per_carton, carton_surcharge_reason FROM "
                + "ordering.order_line WHERE order_id = ?", orderId)).satisfies(row -> {
            assertThat((BigDecimal) row.get("carton_surcharge_per_carton")).isEqualByComparingTo("2000");
            assertThat(row.get("carton_surcharge_reason")).isEqualTo("Double packing against damp");
        });
        assertThat((BigDecimal) jdbc.queryForObject("SELECT amount FROM ordering.order_fee_line WHERE order_id = ? "
                + "AND kind = 'CARTON_SURCHARGE'", BigDecimal.class, orderId)).isEqualByComparingTo("40000");

    }

    /**
     * D146: the fee starts from the point of the warehouse's address. A quote sent while the warehouse had none keeps
     * its SENT figures when the address is set once afterwards; an estimate asked before the setting (origin key
     * {@code none}) is the one case that goes stale, and estimated again it carries the warehouse's point as its key.
     */
    @Test
    @DisplayName("D146: setting a warehouse's address once changes no sent figure; only an estimate asked before it is "
            + "estimated again")
    void settingTheWarehouseAddressKeepsSentFigures() {
        UUID warehouse = new com.stockflow.support.StaffFixtures(jdbc, tx, entityManager).otherWarehouse().id();
        Quotes.QuoteView first = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, draftFrom(warehouse)));
        var firstEstimate = budgets.estimate(sales, estimate(first));
        Quotes.QuoteView sent = quotes.send(sales, first.id(), quotes.get(sales, first.id()).version());
        Quotes.QuoteView second = quotes.create(sales, com.stockflow.support.QuoteProjects.create(jdbc,
                UUID.randomUUID(), customerId, draftFrom(warehouse)));
        budgets.estimate(sales, estimate(second));
        String sentBefore = sentRow(sent.id());
        assertThat(jdbc.queryForObject("SELECT freight_origin_key FROM ordering.quote_shipping_estimate WHERE id = ?",
                String.class, firstEstimate.estimateId())).isEqualTo("none");

        // The one-time setting, as POST /warehouses/{id}/address writes it (tg_warehouse_address_set_once lets it by).
        tx.executeWithoutResult(s -> jdbc.update("UPDATE warehouse.warehouse SET address = '12 Đường Goong', "
                + "latitude = ?, longitude = ?, geo_source = 'GOONG' WHERE id = ?",
                ReferenceRows.WAREHOUSE_POINT.latitude(), ReferenceRows.WAREHOUSE_POINT.longitude(), warehouse));

        assertThat(sentRow(sent.id())).as("the SENT snapshot is not touched").isEqualTo(sentBefore);
        assertThat(quotes.get(portal, sent.id()).fees()).filteredOn(f -> f.kind() == FeeKind.SHIPPING_FEE)
                .singleElement().satisfies(f -> assertThat(f.amount()).isEqualByComparingTo("100000"));
        assertThatThrownBy(() -> quotes.send(sales, second.id(), quotes.get(sales, second.id()).version()))
                .extracting(QuoteFreightIntegrationTest::code).isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE);
        var again = budgets.estimate(sales, estimate(second));
        assertThat(jdbc.queryForObject("SELECT freight_origin_key FROM ordering.quote_shipping_estimate WHERE id = ?",
                String.class, again.estimateId())).isEqualTo("10.800000,106.650000");
        assertThat(quotes.send(sales, second.id(), quotes.get(sales, second.id()).version()).status())
                .isEqualTo(QuoteStatus.SENT);
    }

    private Quotes.Draft draftFrom(UUID warehouse) {
        return new Quotes.Draft(Instant.now().plus(Duration.ofDays(7)), null, List.of(new Quotes.Line(sku, 20,
                List.of(new Quotes.Tier(2, new BigDecimal("3000"))), false, null, new BigDecimal("5000"))), null,
                List.of(), 2, null, null, addressId, warehouse);
    }

    private String sentRow(UUID quoteId) {
        return String.join("|", jdbc.queryForList("""
                SELECT concat_ws('|', id, shipping_fee, freight_status, freight_km, freight_band_code, freight_fee,
                                 freight_origin_key, freight_batches::text, lines_fingerprint)
                  FROM ordering.quote_shipping_estimate WHERE quote_id = ? AND kind = 'SENT' ORDER BY id""",
                String.class, quoteId));
    }
}
