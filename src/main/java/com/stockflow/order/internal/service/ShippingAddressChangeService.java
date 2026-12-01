package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.Money;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.RecordRetention;
import com.stockflow.common.storage.StagedUploads;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.common.storage.UploadSlot;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.customer.api.CustomerAddressSummary;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.api.ConsentMessages;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderAddressSnapshot;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.TaxRates;
import com.stockflow.order.internal.domain.Vat;
import com.stockflow.order.internal.entity.OrderAddressChangeJpaEntity;
import com.stockflow.order.internal.entity.OrderAddressJpaEmbeddable;
import com.stockflow.order.internal.repository.OrderAddressChangeJpaRepository;
import com.stockflow.payment.api.AddressChangeFees;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * See {@link ShippingAddressChanges}. Shaped as a window move ({@code DeliveryBatchService.changeWindow}), whose
 * consent rules it copies: not transactional itself; (1) a short transaction checks the request against the order
 * under its row lock - the lock the first label takes ({@code OrderServiceImpl.recordFirstLabel}) - and settles a
 * request that changes nothing; (2) an evidence file is checked and kept with no transaction open, so no row lock is
 * held across the file transfer; (3) the write transaction locks the order again, checks again, changes the address,
 * charges a surcharge above 0 through payment and records the change. Lock order: {@code customer_order}, then
 * payment's installments ({@code InstallmentOrders}).
 *
 * <p>The surcharge is a charge for carriage, so it is taxed as the order's {@code SHIPPING_FEE} line (QUYET-DINH C3,
 * revised 29/11): the STANDARD class (D31), at its rate on the change's day ({@link TaxRates#onDay}, a reduction
 * period included), rounded to the dong as {@code OrderFee.of} taxes the fee. The fee item collects the surcharge with
 * its VAT; the net amount, rate and VAT stay on the change, where the order's invoices read them.</p>
 */
@Service
@Transactional
class ShippingAddressChangeService implements ShippingAddressChanges {

    private static final Logger log = LoggerFactory.getLogger(ShippingAddressChangeService.class);
    private static final String SHIPPING = "SHIPPING";
    static final int MAX_NOTE = 1000;
    /** {@code ShippingAddressChangeRequest}'s ceiling: twelve digits of dong. */
    static final BigDecimal MAX_SURCHARGE = new BigDecimal("999999999999");
    /** As many of the customer's latest messages as the window move's picker offers. */
    private static final int CONSENT_MESSAGES_LIMIT = DeliveryBatchService.CONSENT_MESSAGES_LIMIT;

    private final OrderRepository repository;
    private final OrderAddressChangeJpaRepository changes;
    private final CustomerService customers;
    private final OrderService orders;
    private final SalesContractRepository contracts;
    private final ConsentMessages consentMessages;
    private final FileTransfers files;
    private final StagedUploads staged;
    private final TransactionTemplate tx;
    private final TaxRates taxRates;
    /** Payment's side of the surcharge: the fee item that collects it with its VAT. */
    private final AddressChangeFees fees;
    private final Clock clock;

    ShippingAddressChangeService(OrderRepository repository, OrderAddressChangeJpaRepository changes,
                                 CustomerService customers, OrderService orders, SalesContractRepository contracts,
                                 ConsentMessages consentMessages, FileTransfers files, StagedUploads staged,
                                 TransactionTemplate tx, TaxRates taxRates, AddressChangeFees fees,
                                 Clock clock) {
        this.repository = repository;
        this.changes = changes;
        this.customers = customers;
        this.orders = orders;
        this.contracts = contracts;
        this.consentMessages = consentMessages;
        this.files = files;
        this.staged = staged;
        this.tx = tx;
        this.taxRates = taxRates;
        this.fees = fees;
        this.clock = clock;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Auditable(action = AuditAction.UPDATE, resourceType = "order-shipping-address", resourceId = "#orderId")
    public OrderSummary change(CurrentUser user, UUID orderId, AddressChange change, Runnable inTransaction) {
        if (change == null || change.shippingAddressId() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "shippingAddressId is required");
        }
        UUID by = user.userId();
        Boolean nothingToDo = tx.execute(status -> {
            Order order = locked(orderId);
            Checked checked = check(order, change, by);
            if (checked == null) {
                inTransaction.run();
                return true;
            }
            return false;
        });
        if (Boolean.TRUE.equals(nothingToDo) || change.evidenceUploadId() == null) {
            return Boolean.TRUE.equals(nothingToDo) ? orders.findById(orderId).orElseThrow()
                    : tx.execute(status -> record(orderId, change, by, null, inTransaction).summary());
        }
        try (PreparedFiles prepared = IncomingFiles.uploaded(by, List.of(change.evidenceUploadId()))
                .prepare(FileCategory.DOCUMENT, files, staged)) {
            StoredFile stored = prepared.single().file();
            return tx.execute(status -> {
                Recorded recorded = record(orderId, change, by, stored, inTransaction);
                // Only a change row that names the file keeps it (BE-2 review m2): when the write found the address
                // already moved, no row points at it, and close() deletes what no transaction adopted.
                if (recorded.written()) {
                    prepared.adopt();
                    files.retainAfterCommit(stored.key(), RecordRetention.SALES_CONTRACT);
                }
                return recorded.summary();
            });
        }
    }

    /** What the write did: the order as it now is, and whether a change row was written. */
    private record Recorded(OrderSummary summary, boolean written) {
    }

    /**
     * The write: the order locked again and every rule checked again - a label, a cancellation or another change may
     * have come in while the file was kept - then the address, the fee item and the change row, in that order.
     */
    private Recorded record(UUID orderId, AddressChange change, UUID by, StoredFile evidence,
                            Runnable inTransaction) {
        Order order = locked(orderId);
        Checked checked = check(order, change, by);
        if (checked == null) {
            // Changed to the same address meanwhile: nothing to record, and the file is not claimed.
            inTransaction.run();
            return new Recorded(orders.findById(orderId).orElseThrow(), false);
        }
        OrderAddressSnapshot previous = order.shippingAddress();
        order.changeShippingAddress(checked.to());
        repository.save(order);
        Instant now = clock.instant();
        UUID changeId = Identifiers.newId();
        BigDecimal surcharge = checked.signed() ? change.surcharge() : null;
        BigDecimal rate = null;
        BigDecimal tax = null;
        UUID feeInstallmentId = null;
        if (surcharge != null && surcharge.signum() > 0) {
            rate = surchargeTaxRate(now);
            tax = surchargeTax(surcharge, rate);
            feeInstallmentId = fees.charge(new AddressChangeFees.ChargeAddressChange(orderId, changeId,
                    surcharge, tax, by, now));
        }
        String note = change.note() == null || change.note().isBlank() ? null : change.note().strip();
        changes.save(new OrderAddressChangeJpaEntity(changeId, orderId, order.status().name(), toEntity(previous),
                toEntity(order.shippingAddress()), by, now, checked.signed(), note,
                evidence == null ? null : evidence.key(), evidence == null ? null : evidence.originalName(),
                checked.signed() ? change.evidenceMessageId() : null, surcharge, rate, tax, feeInstallmentId));
        inTransaction.run();
        log.info("Order {}: delivery address changed by {}{}", order.orderNumber(), by, checked.signed()
                ? " after signing, surcharge " + surcharge.toPlainString() + " before VAT" : "");
        return new Recorded(orders.findById(orderId).orElseThrow(), true);
    }

    /** STANDARD on the change's day: the class and the rate the order's shipping fee line would take that day. */
    private BigDecimal surchargeTaxRate(Instant at) {
        BigDecimal rate = taxRates.onDay(BusinessCalendar.date(at)).get(TaxRates.STANDARD);
        if (rate == null) {
            throw new IllegalStateException("No STANDARD VAT rate on " + BusinessCalendar.date(at));
        }
        return Vat.rate(rate);
    }

    /** {@code Vat.of}: line by line, half up to the dong - exactly as {@code OrderFee.of} taxes the shipping fee. */
    static BigDecimal surchargeTax(BigDecimal surcharge, BigDecimal rate) {
        return Vat.of(new Money(surcharge, Money.VND), rate).amount();
    }

    /** A request checked against the order: where the address goes, and whether the contract is signed. */
    private record Checked(OrderAddressSnapshot to, boolean signed) {
    }

    /**
     * The rules against the order as it stands; null when the address named is the one the order has (nothing to do).
     * The shape of the request depends on whether the contract is signed, so it is checked here, under the lock.
     */
    private Checked check(Order order, AddressChange change, UUID by) {
        boolean signed = signed(order);
        requireWellFormed(change, signed);
        OrderAddressSnapshot to = addressBookEntry(order, change.shippingAddressId(), by);
        // The order's own rules first (cancelled, labelled, a status where the address does not move): checked by
        // asking it to keep its address, which changes nothing and refuses as a real change would.
        if (order.shippingAddress() != null) {
            order.changeShippingAddress(order.shippingAddress());
        }
        if (to.equals(order.shippingAddress())) {
            return null;
        }
        if (signed && change.evidenceMessageId() != null) {
            // 17 BR-28, copied: the consent is a message the customer sent, in their own conversation (about this
            // order, or about none).
            boolean theirs = consentMessages.find(change.evidenceMessageId())
                    .filter(m -> m.fromCustomer() && order.customerId() != null
                            && order.customerId().equals(m.customerId())
                            && (m.orderId() == null || m.orderId().equals(order.id().value())))
                    .isPresent();
            if (!theirs) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("The consent is a chat message the customer "
                        + "of order %s sent in their own conversation").formatted(order.orderNumber()));
            }
        }
        return new Checked(to, signed);
    }

    /** Signed: the order is paid by its contract and the contract has its signing day (QUYET-DINH C3). */
    private boolean signed(Order order) {
        return order.paidByContract() && contracts.findLiveByOrderId(order.id().value())
                .filter(contract -> contract.signedOn() != null).isPresent();
    }

    /**
     * AC3: signed - a note, exactly one evidence and the surcharge before VAT (0 allowed); not signed - as before, no
     * evidence and no surcharge, an optional note.
     */
    static void requireWellFormed(AddressChange change, boolean signed) {
        if (change.note() != null && change.note().strip().length() > MAX_NOTE) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A note is at most " + MAX_NOTE + " characters");
        }
        BigDecimal surcharge = change.surcharge();
        if (surcharge != null && (surcharge.signum() < 0 || surcharge.stripTrailingZeros().scale() > 0
                || surcharge.compareTo(MAX_SURCHARGE) > 0)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The surcharge is whole VND, 0 to "
                    + MAX_SURCHARGE.toPlainString());
        }
        boolean evidence = change.evidenceUploadId() != null || change.evidenceMessageId() != null;
        if (!signed) {
            if (evidence || surcharge != null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The contract is not signed: the address "
                        + "changes without the customer's consent on record and without a surcharge");
            }
            return;
        }
        if (change.note() == null || change.note().isBlank()
                || (change.evidenceUploadId() == null) == (change.evidenceMessageId() == null)) {
            throw new BusinessException(ErrorCode.ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED, "The contract is signed: "
                    + "the change needs a note and the customer's consent, one file or one chat message");
        }
        if (surcharge == null) {
            throw new BusinessException(ErrorCode.ORDER_ADDRESS_CHANGE_SURCHARGE_REQUIRED, "The contract is signed: "
                    + "state the shipping surcharge agreed with the customer, before VAT, 0 for none");
        }
    }

    @Override
    @Transactional(readOnly = true)
    public UploadSlot beginEvidenceUpload(CurrentUser user, UUID orderId, UploadSlotRequest request) {
        Order order = readable(orderId);
        // A slot for an address that no longer changes would only collect a file nobody can use.
        if (order.shippingAddress() != null) {
            order.changeShippingAddress(order.shippingAddress());
        }
        return staged.begin(FileCategory.DOCUMENT, user.userId(), request);
    }

    @Override
    @Transactional(readOnly = true)
    public List<DeliveryBatchService.ConsentMessageView> consentMessages(CurrentUser user, UUID orderId) {
        Order order = readable(orderId);
        if (order.customerId() == null) {
            return List.of();
        }
        return consentMessages.customerMessages(order.customerId(), order.id().value(), CONSENT_MESSAGES_LIMIT, user)
                .stream().map(m -> new DeliveryBatchService.ConsentMessageView(m.messageId(), m.kind(), m.text(),
                        m.subject(), m.sentAt())).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<Change> changes(UUID orderId) {
        return changes.findByOrderIdOrderByChangedAtAscIdAsc(orderId).stream()
                .map(row -> new Change(OrderStatus.valueOf(row.getOrderStatus()), toSummary(row.getPreviousAddress()),
                        toSummary(row.getNewAddress()), row.getChangedBy(), row.getChangedAt()))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<SignedChange> signedChanges(UUID orderId) {
        return changes.findByOrderIdOrderByChangedAtAscIdAsc(orderId).stream()
                .filter(OrderAddressChangeJpaEntity::isContractSigned)
                .map(row -> new SignedChange(row.getId(), toSnapshot(row.getPreviousAddress()),
                        toSnapshot(row.getNewAddress()), row.getChangedAt(), row.getSurcharge(),
                        row.getSurchargeTaxRate(), row.getSurchargeTaxAmount()))
                .toList();
    }

    /** The order under its row lock, as the label takes it; not scoped - the permission's scope is ALL. */
    private Order locked(UUID orderId) {
        return repository.findByIdForUpdate(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
    }

    /** A read for a slot or the picker: the order as the caller's data scope sees it, no lock. */
    private Order readable(UUID orderId) {
        return repository.findByIdInScopeForReading(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
    }

    /**
     * The customer's shipping address named (14 §4.2 step 9): 404 {@code ADDRESS_NOT_FOUND} when it is not one of the
     * order's customer's, 400 for a billing address - as the order's first address was chosen.
     */
    private OrderAddressSnapshot addressBookEntry(Order order, UUID addressId, UUID by) {
        CustomerAddressSummary address = order.customerId() == null ? null
                : customers.listAddresses(order.customerId(), by, true).stream()
                        .filter(entry -> entry.addressId().equals(addressId)).findFirst().orElse(null);
        if (address == null) {
            throw new BusinessException(ErrorCode.ADDRESS_NOT_FOUND);
        }
        if (!SHIPPING.equals(address.type())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Address is not a " + SHIPPING + " address");
        }
        return new OrderAddressSnapshot(address.recipientName(), address.phone(), address.line1(), address.line2(),
                address.wardCode(), address.wardName(), address.provinceCode(), address.provinceName(),
                address.countryCode(), address.postalCode(), address.geo());
    }

    private static OrderAddressJpaEmbeddable toEntity(OrderAddressSnapshot address) {
        return address == null ? null : new OrderAddressJpaEmbeddable(address.recipientName(), address.phone(),
                address.line1(), address.line2(), address.wardCode(), address.wardName(), address.provinceCode(),
                address.provinceName(), address.countryCode(), address.postalCode(), address.geo());
    }

    private static OrderAddressSnapshot toSnapshot(OrderAddressJpaEmbeddable address) {
        return address == null || address.getRecipientName() == null ? null
                : new OrderAddressSnapshot(address.getRecipientName(), address.getPhone(), address.getLine1(),
                        address.getLine2(), address.getWardCode(), address.getWardName(), address.getProvinceCode(),
                        address.getProvinceName(), address.getCountryCode(), address.getPostalCode(),
                        address.getGeo());
    }

    private static OrderSummary.AddressSummary toSummary(OrderAddressJpaEmbeddable address) {
        return address == null || address.getRecipientName() == null ? null
                : new OrderSummary.AddressSummary(address.getRecipientName(), address.getPhone(), address.getLine1(),
                        address.getLine2(), address.getWardCode(), address.getWardName(), address.getProvinceCode(),
                        address.getProvinceName(), address.getCountryCode(), address.getPostalCode(),
                        address.getGeo());
    }
}
