package com.stockflow.order.internal.service;

import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.storage.UploadSlot;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.internal.domain.OrderAddressSnapshot;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * WF04 G2 (kltn-docs 17 §4.7 steps 23-24, BR-16; 08 BR-04): Sales change an order's delivery address, chosen from the
 * customer's address book (14 §4.2 step 9), until its first carton is labelled - the "held ADDRESS, corrected, released"
 * of 08 §6. Every change is kept and shown in the order's history.
 *
 * <p>Once the contract is signed the address is part of what was signed (HOP-DONG-API-2 AC; QUYET-DINH C3): it changes
 * only with the customer's consent on record - a file, or a chat message of theirs, as a delivery window moves (17
 * BR-28) - a note, and the shipping surcharge agreed with them, before VAT, 0 for none. The address changes the moment
 * the consent is recorded; the change goes on the contract's appendix, and a surcharge above 0 is taxed as the order's
 * shipping fee line and collected as a fee item of the contract.</p>
 */
public interface ShippingAddressChanges {

    /**
     * What Sales sends to change the address. Before signing only {@code shippingAddressId} (and an optional note);
     * after signing also the note, exactly one of {@code evidenceUploadId} / {@code evidenceMessageId}, and the
     * {@code surcharge} before VAT.
     */
    record AddressChange(UUID shippingAddressId, String note, UUID evidenceUploadId, UUID evidenceMessageId,
                         BigDecimal surcharge) {

        /** A change of a DRAFT order's address: no consent, no surcharge. */
        public AddressChange(UUID shippingAddressId) {
            this(shippingAddressId, null, null, null, null);
        }
    }

    /**
     * The order's delivery address becomes the customer's shipping address named; the same address again changes
     * nothing, records nothing and charges nothing (an evidence upload sent with it stays unclaimed). Not transactional
     * itself: an evidence file is checked and kept with no lock held, then the change is written under the order's
     * lock. {@code inTransaction} runs in the transaction that settles the request - the change's, or the one that
     * found nothing to change - so what the caller records with it commits with it.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND} (the order); {@code ADDRESS_NOT_FOUND} (not
     *         an address of the order's customer); {@code VALIDATION_FAILED} (a billing address, a malformed request, a
     *         consent message that is not the customer's own); {@code ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED},
     *         {@code ORDER_ADDRESS_CHANGE_SURCHARGE_REQUIRED} (signed contract); {@code ORDER_CANCELLED};
     *         {@code ORDER_ADDRESS_LOCKED} once a carton of the order is labelled, or in a status where the address
     *         does not change
     */
    OrderSummary change(CurrentUser user, UUID orderId, AddressChange change, Runnable inTransaction);

    /**
     * Where the browser uploads the customer's consent to the change (AC1), as for a window move.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND}; {@code ORDER_ADDRESS_LOCKED} (or
     *         {@code ORDER_CANCELLED}) when the address no longer changes
     */
    UploadSlot beginEvidenceUpload(CurrentUser user, UUID orderId, UploadSlotRequest request);

    /**
     * The messages the order's customer sent that Sales may cite as consent (AC2): in the customer's own conversations
     * about this order or about none, newest first - the window rule without a batch - and only those of conversations
     * {@code user} may read on the staff chat screen ({@link com.stockflow.order.api.ConsentMessages#customerMessages}):
     * a salesperson who may change the address but does not look after the customer is offered none, and cites an
     * uploaded file instead (BE-2 review S2-2).
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND}
     */
    List<DeliveryBatchService.ConsentMessageView> consentMessages(CurrentUser user, UUID orderId);

    /** Every change of the order's delivery address, oldest first. */
    List<Change> changes(UUID orderId);

    /**
     * The changes made after the contract was signed, oldest first: what the contract's appendix states and the
     * surcharges the order's invoices carry.
     */
    List<SignedChange> signedChanges(UUID orderId);

    /**
     * One change: the order's status then, the address before (null for none) and after, who and when.
     */
    record Change(OrderStatus orderStatus, OrderSummary.AddressSummary previous, OrderSummary.AddressSummary next,
                  UUID changedBy, Instant changedAt) {
    }

    /**
     * A change made under a signed contract.
     *
     * @param previous           the address before it - for the first one, the address as signed
     * @param surcharge          before VAT, whole VND, 0 for none
     * @param surchargeTaxRate   the STANDARD rate of the change's day; null for no surcharge
     * @param surchargeTaxAmount its VAT; null for no surcharge
     */
    record SignedChange(UUID id, OrderAddressSnapshot previous, OrderAddressSnapshot next, Instant changedAt,
                        BigDecimal surcharge, BigDecimal surchargeTaxRate, BigDecimal surchargeTaxAmount) {

        /** Whether the change costs the customer something, so it has a fee item and an invoice line. */
        public boolean surcharged() {
            return surcharge != null && surcharge.signum() > 0;
        }
    }
}
