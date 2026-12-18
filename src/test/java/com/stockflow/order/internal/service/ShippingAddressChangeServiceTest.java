package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.Money;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.StagedUploads;
import com.stockflow.customer.api.CustomerAddressSummary;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.ConsentMessages;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderAddressSnapshot;
import com.stockflow.order.internal.domain.OrderFee;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.TaxRates;
import com.stockflow.order.internal.entity.OrderAddressChangeJpaEntity;
import com.stockflow.order.internal.repository.OrderAddressChangeJpaRepository;
import com.stockflow.payment.api.AddressChangeFees;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * HOP-DONG-API-2 AC3 (QUYET-DINH C3 as revised 29/11): after signing the address changes with a note and the customer's
 * consent. Owner decision 18/12/2026: the surcharge is no part of the change - the Accountant enters it once, before VAT;
 * it is taxed as carriage - STANDARD at the rate of the entry's day, {@code Vat.of} - and charged with its VAT; 0 charges
 * nothing. Before signing, as before. The order
 * and its contract are stand-ins: the subject is what the service checks, computes and hands over.
 */
class ShippingAddressChangeServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");
    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final UUID NEW_ADDRESS = UUID.randomUUID();
    private static final OrderAddressSnapshot SIGNED_ADDRESS = new OrderAddressSnapshot("Kho A", "0901234567",
            "1 Lê Lợi", null, "26734", "Phường Bến Nghé", "79", "TP. Hồ Chí Minh", "VN", null);

    private final OrderRepository orders = mock(OrderRepository.class);
    private final OrderAddressChangeJpaRepository changes = mock(OrderAddressChangeJpaRepository.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final OrderService orderService = mock(OrderService.class);
    private final SalesContractRepository contracts = mock(SalesContractRepository.class);
    private final ConsentMessages consentMessages = mock(ConsentMessages.class);
    private final FileTransfers files = mock(FileTransfers.class);
    private final StagedUploads staged = mock(StagedUploads.class);
    private final TaxRates taxRates = mock(TaxRates.class);
    private final AddressChangeFees fees = mock(AddressChangeFees.class);
    private final UUID feeItem = UUID.randomUUID();
    private final ShippingAddressChangeService service = new ShippingAddressChangeService(orders, changes, customers,
            orderService, contracts, consentMessages, files, staged,
            new TransactionTemplate(mock(PlatformTransactionManager.class)), taxRates,
            fees,
            Clock.fixed(NOW, ZoneOffset.UTC), mock(OrderEventPublisher.class),
            mock(com.stockflow.order.internal.repository.PricingRequestQueries.class));
    private final CurrentUser sales = new CurrentUser(UUID.randomUUID(), "sales", Set.of(Role.SALES_STAFF), Set.of(),
            DataScope.ALL, Set.of(), Set.of());
    private final AtomicInteger recorded = new AtomicInteger();
    private Order order;

    @BeforeEach
    void aSignedOrderPicking() {
        order = order(true);
        SalesContract contract = mock(SalesContract.class);
        when(contract.signedOn()).thenReturn(LocalDate.of(2026, 11, 20));
        when(contracts.findLiveByOrderId(ORDER)).thenReturn(Optional.of(contract));
        when(customers.listAddresses(any(), any(), anyBoolean())).thenReturn(List.of(new CustomerAddressSummary(
                NEW_ADDRESS, CUSTOMER, "SHIPPING", "Kho B", "0907654321", "9 Hai Bà Trưng", null, "26737",
                "Phường Đa Kao", "79", "TP. Hồ Chí Minh", "VN", null, false, 0)));
        when(orderService.findById(ORDER)).thenReturn(Optional.of(mock(OrderSummary.class)));
        when(taxRates.onDay(any())).thenReturn(Map.of(TaxRates.STANDARD, new BigDecimal("10.00")));
        when(fees.charge(any())).thenReturn(feeItem);
    }

    private Order order(boolean signed) {
        Order stub = mock(Order.class);
        when(stub.id()).thenReturn(new OrderId(ORDER));
        when(stub.orderNumber()).thenReturn(OrderNumber.of(LocalDate.of(2026, 11, 2), 7));
        when(stub.customerId()).thenReturn(CUSTOMER);
        when(stub.status()).thenReturn(signed ? OrderStatus.PICKING : OrderStatus.DRAFT);
        when(stub.paidByContract()).thenReturn(signed);
        when(stub.shippingAddress()).thenReturn(SIGNED_ADDRESS);
        when(stub.changeShippingAddress(any())).thenReturn(true);
        when(orders.findByIdForUpdate(new OrderId(ORDER))).thenReturn(Optional.of(stub));
        return stub;
    }

    private ShippingAddressChanges.AddressChange byMessage() {
        return new ShippingAddressChanges.AddressChange(NEW_ADDRESS, "Khách đồng ý qua chat", null, theirMessage());
    }

    /** A change recorded after signing, its surcharge pending; the native entry writes one row. */
    private OrderAddressChangeJpaEntity pendingChange() {
        OrderAddressChangeJpaEntity row = new OrderAddressChangeJpaEntity(UUID.randomUUID(), ORDER, "PICKING", null,
                null, sales.userId(), NOW, true, "Khách đồng ý qua chat", null, null, UUID.randomUUID(), null, null,
                null, null);
        when(changes.findById(row.getId())).thenReturn(Optional.of(row));
        when(changes.enterSurcharge(any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        return row;
    }

    private UUID theirMessage() {
        UUID message = UUID.randomUUID();
        when(consentMessages.find(message)).thenReturn(Optional.of(new ConsentMessages.Message(message, CUSTOMER, true,
                false)));
        return message;
    }

    private OrderAddressChangeJpaEntity change(ShippingAddressChanges.AddressChange request) {
        service.change(sales, ORDER, request, recorded::incrementAndGet);
        ArgumentCaptor<OrderAddressChangeJpaEntity> row = ArgumentCaptor.forClass(OrderAddressChangeJpaEntity.class);
        verify(changes).save(row.capture());
        return row.getValue();
    }

    private static ErrorCode refusal(Runnable call) {
        Throwable thrown = catchThrowable(call::run);
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    @Test
    @DisplayName("after signing the change is recorded with no surcharge and charges nothing: the Accountant enters it")
    void aSignedChangeWaitsForTheAccountant() {
        OrderAddressChangeJpaEntity row = change(byMessage());

        assertThat(row.isContractSigned()).isTrue();
        assertThat(row.getNote()).isEqualTo("Khách đồng ý qua chat");
        assertThat(row.getEvidenceMessageId()).isNotNull();
        assertThat(row.getSurcharge()).as("pending").isNull();
        assertThat(row.surchargePending()).isTrue();
        verifyNoInteractions(fees);
        assertThat(recorded).as("the on-behalf entry, in the change's transaction").hasValue(1);
    }

    @Test
    @DisplayName("VAT as carriage: 1 000 005 at STANDARD 10% is 100 001 (half up), as OrderFee.of taxes a fee; the fee "
            + "item is charged with both, by the Accountant, now; the row takes rate, tax and fee item once")
    void theSurchargeIsTaxedAsCarriage() {
        OrderAddressChangeJpaEntity row = pendingChange();
        UUID accountant = UUID.randomUUID();

        service.enterSurcharge(ORDER, row.getId(), new BigDecimal("1000005"), accountant);

        BigDecimal asShippingFee = OrderFee.of(UUID.randomUUID(), FeeKind.SHIPPING_FEE, null, Money.vnd(1_000_005),
                BigDecimal.TEN).taxAmount().amount();
        assertThat(asShippingFee).isEqualByComparingTo("100001");
        verify(fees).charge(new AddressChangeFees.ChargeAddressChange(ORDER, row.getId(), new BigDecimal("1000005"),
                asShippingFee, accountant, NOW));
        verify(changes).enterSurcharge(row.getId(), new BigDecimal("1000005"), new BigDecimal("10.00"), asShippingFee,
                feeItem, accountant, NOW);
    }

    @Test
    @DisplayName("the rate of the entry's day: inside a tax_rate_period lowering STANDARD to 8%, 1 000 000 is taxed "
            + "80 000")
    void theRateOfTheEntrysDay() {
        when(taxRates.onDay(BusinessCalendar.date(NOW))).thenReturn(Map.of(TaxRates.STANDARD, new BigDecimal("8.00")));
        OrderAddressChangeJpaEntity row = pendingChange();

        service.enterSurcharge(ORDER, row.getId(), new BigDecimal("1000000"), sales.userId());

        verify(fees).charge(new AddressChangeFees.ChargeAddressChange(ORDER, row.getId(), new BigDecimal("1000000"),
                new BigDecimal("80000"), sales.userId(), NOW));
    }

    @Test
    @DisplayName("surcharge 0: AddressChangeFees is never called, no rate, no tax, no fee item; entered once")
    void noSurchargeChargesNothing() {
        OrderAddressChangeJpaEntity row = pendingChange();

        service.enterSurcharge(ORDER, row.getId(), BigDecimal.ZERO, sales.userId());

        verifyNoInteractions(fees);
        verify(changes).enterSurcharge(row.getId(), BigDecimal.ZERO, null, null, null, sales.userId(), NOW);
        verify(taxRates, never()).onDay(any());
        when(changes.enterSurcharge(any(), any(), any(), any(), any(), any(), any())).thenReturn(0);
        assertThat(refusal(() -> service.enterSurcharge(ORDER, row.getId(), BigDecimal.ZERO, sales.userId())))
                .as("entered meanwhile").isEqualTo(ErrorCode.ORDER_ADDRESS_CHANGE_SURCHARGE_ALREADY_ENTERED);
    }

    @Test
    @DisplayName("the entry is refused on a change before signing, on an amount not whole dong, and on another order's "
            + "change")
    void anEntryIsRefusedWhereNoneIsDue() {
        OrderAddressChangeJpaEntity unsigned = new OrderAddressChangeJpaEntity(UUID.randomUUID(), ORDER, "DRAFT", null,
                null, sales.userId(), NOW);
        when(changes.findById(unsigned.getId())).thenReturn(Optional.of(unsigned));
        assertThat(refusal(() -> service.enterSurcharge(ORDER, unsigned.getId(), BigDecimal.ONE, sales.userId())))
                .isEqualTo(ErrorCode.ORDER_ADDRESS_CHANGE_SURCHARGE_NOT_EXPECTED);
        assertThat(refusal(() -> service.enterSurcharge(ORDER, unsigned.getId(), new BigDecimal("1000.5"),
                sales.userId()))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refusal(() -> service.enterSurcharge(UUID.randomUUID(), unsigned.getId(), BigDecimal.ONE,
                sales.userId()))).isEqualTo(ErrorCode.NOT_FOUND);
        verifyNoInteractions(fees);
    }

    @Test
    @DisplayName("LC-SAUXEP: a carton of the order is on a truck - ORDER_ALREADY_LOADING comes first, before the evidence "
            + "and the surcharge are looked at")
    void loadingIsRefusedBeforeTheShapeOfTheRequest() {
        when(order.changeShippingAddress(any())).thenThrow(new BusinessException(ErrorCode.ORDER_ALREADY_LOADING,
                "a carton is on a truck"));

        // No note, no evidence, no surcharge: on a signed contract that is a malformed request, but the loading cut-off wins.
        assertThat(refusal(() -> service.change(sales, ORDER, new ShippingAddressChanges.AddressChange(NEW_ADDRESS,
                null, null, null), recorded::incrementAndGet))).isEqualTo(ErrorCode.ORDER_ALREADY_LOADING);
        verify(changes, never()).save(any());
        assertThat(recorded).hasValue(0);
    }

    @Test
    @DisplayName("signed: a note and exactly one evidence are required - refused before anything changes")
    void aSignedContractNeedsConsentAndNote() {
        UUID message = theirMessage();
        assertThat(refusal(() -> service.change(sales, ORDER, new ShippingAddressChanges.AddressChange(NEW_ADDRESS,
                null, null, message), recorded::incrementAndGet)))
                .as("no note").isEqualTo(ErrorCode.ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED);
        assertThat(refusal(() -> service.change(sales, ORDER, new ShippingAddressChanges.AddressChange(NEW_ADDRESS,
                "ok", null, null), recorded::incrementAndGet)))
                .as("no evidence").isEqualTo(ErrorCode.ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED);
        assertThat(refusal(() -> service.change(sales, ORDER, new ShippingAddressChanges.AddressChange(NEW_ADDRESS,
                "ok", UUID.randomUUID(), message), recorded::incrementAndGet)))
                .as("both a file and a message").isEqualTo(ErrorCode.ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED);
        UUID someoneElses = UUID.randomUUID();
        when(consentMessages.find(someoneElses)).thenReturn(Optional.of(new ConsentMessages.Message(someoneElses,
                UUID.randomUUID(), true, false)));
        assertThat(refusal(() -> service.change(sales, ORDER, new ShippingAddressChanges.AddressChange(NEW_ADDRESS,
                "ok", null, someoneElses), recorded::incrementAndGet)))
                .as("a message not the customer's own").isEqualTo(ErrorCode.VALIDATION_FAILED);

        verify(order, never()).changeShippingAddress(org.mockito.ArgumentMatchers.argThat(to -> to != SIGNED_ADDRESS));
        verify(changes, never()).save(any());
        verifyNoInteractions(fees);
        assertThat(recorded).hasValue(0);
    }

    @Test
    @DisplayName("not signed: as before - an optional note, no evidence (400 VALIDATION_FAILED)")
    void aDraftOrderChangesAsBefore() {
        order(false);
        assertThat(refusal(() -> service.change(sales, ORDER, byMessage(), recorded::incrementAndGet)))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);

        OrderAddressChangeJpaEntity row = change(new ShippingAddressChanges.AddressChange(NEW_ADDRESS));
        assertThat(row.isContractSigned()).isFalse();
        assertThat(row.getNote()).isNull();
        assertThat(row.getSurcharge()).isNull();
        verifyNoInteractions(fees);
    }

    @Test
    @DisplayName("the same address again: 200, nothing recorded, no fee, the upload left unclaimed")
    void theSameAddressAgainChangesNothing() {
        when(customers.listAddresses(any(), any(), anyBoolean())).thenReturn(List.of(new CustomerAddressSummary(
                NEW_ADDRESS, CUSTOMER, "SHIPPING", "Kho A", "0901234567", "1 Lê Lợi", null, "26734", "Phường Bến Nghé",
                "79", "TP. Hồ Chí Minh", "VN", null, false, 0)));

        service.change(sales, ORDER, new ShippingAddressChanges.AddressChange(NEW_ADDRESS, "again", UUID.randomUUID(),
                null), recorded::incrementAndGet);

        verify(changes, never()).save(any());
        verifyNoInteractions(fees, files, staged);
        assertThat(recorded).as("the request is settled in the transaction that found nothing to do").hasValue(1);
    }

    /** A consent file uploaded and accepted: what {@code StagedUploads.accept} hands the change. */
    private com.stockflow.common.storage.PreparedFiles anUploadedFile(UUID uploadId) {
        com.stockflow.common.storage.PreparedFiles prepared = mock(com.stockflow.common.storage.PreparedFiles.class);
        com.stockflow.common.storage.StoredFile stored = mock(com.stockflow.common.storage.StoredFile.class);
        when(stored.key()).thenReturn("documents/consent-" + uploadId + ".pdf");
        when(stored.originalName()).thenReturn("dong-y.pdf");
        when(prepared.single()).thenReturn(new com.stockflow.common.storage.PreparedFiles.PreparedFile(stored, "sha"));
        when(staged.accept(any(), any(), any())).thenReturn(prepared);
        return prepared;
    }

    @Test
    @DisplayName("a consent file is adopted and kept with the contract when the change row naming it is written")
    void aWrittenChangeKeepsItsFile() {
        UUID upload = UUID.randomUUID();
        com.stockflow.common.storage.PreparedFiles prepared = anUploadedFile(upload);

        OrderAddressChangeJpaEntity row = change(new ShippingAddressChanges.AddressChange(NEW_ADDRESS, "Khách ký giấy",
                upload, null));

        assertThat(row.getEvidenceFileKey()).isEqualTo("documents/consent-" + upload + ".pdf");
        verify(prepared).adopt();
        verify(files).retainAfterCommit("documents/consent-" + upload + ".pdf",
                com.stockflow.common.storage.RecordRetention.SALES_CONTRACT);
    }

    @Test
    @DisplayName("BE-2 review m2: the address moved to the same place by someone else while the file was kept - the "
            + "write records nothing, so the file is neither adopted nor kept: close() deletes it")
    void aChangeThatTurnsOutTheSameKeepsNoFile() {
        UUID upload = UUID.randomUUID();
        com.stockflow.common.storage.PreparedFiles prepared = anUploadedFile(upload);
        Order first = order;
        Order movedMeanwhile = order(true);
        when(movedMeanwhile.shippingAddress()).thenReturn(new OrderAddressSnapshot("Kho B", "0907654321",
                "9 Hai Bà Trưng", null, "26737", "Phường Đa Kao", "79", "TP. Hồ Chí Minh", "VN", null));
        when(orders.findByIdForUpdate(new OrderId(ORDER))).thenReturn(Optional.of(first), Optional.of(movedMeanwhile));

        service.change(sales, ORDER, new ShippingAddressChanges.AddressChange(NEW_ADDRESS, "Khách ký giấy", upload,
                null), recorded::incrementAndGet);

        verify(changes, never()).save(any());
        verify(prepared, never()).adopt();
        verify(files, never()).retainAfterCommit(any(), any());
        verify(prepared).close();
        verifyNoInteractions(fees);
    }

    @Test
    @DisplayName("the shape of a request is checked as the contract stands: AC3's rules, directly")
    void wellFormed() {
        ShippingAddressChangeService.requireWellFormed(new ShippingAddressChanges.AddressChange(NEW_ADDRESS, "x", null,
                UUID.randomUUID()), true);
        assertThat(refusal(() -> ShippingAddressChangeService.requireWellFormed(new ShippingAddressChanges.AddressChange(
                NEW_ADDRESS, "x".repeat(1001), null, UUID.randomUUID()), true)))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refusal(() -> ShippingAddressChangeService.requireWellFormed(new ShippingAddressChanges.AddressChange(
                NEW_ADDRESS, "x", null, UUID.randomUUID()), false)))
                .as("evidence before signing").isEqualTo(ErrorCode.VALIDATION_FAILED);
    }
}
