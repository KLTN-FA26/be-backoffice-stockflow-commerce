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
 * BR-28) - and a note. The address changes the moment the consent is recorded and the change goes on the contract's
 * appendix. Owner decision 18/12/2026: Sales no longer state a surcharge; the change waits for the Accountant, who
 * enters it once, before VAT, 0 for none ({@link #enterSurcharge}) - nothing waits for that. A surcharge above 0 is
 * taxed as carriage and collected as a fee item of the contract from its entry, and shows on the appendix once
 * entered.</p>
 */
public interface ShippingAddressChanges {

    /**
     * What Sales sends to change the address. Before signing only {@code shippingAddressId} (and an optional note);
     * after signing also the note and exactly one of {@code evidenceUploadId} / {@code evidenceMessageId}. No surcharge
     * (owner decision 18/12/2026): the Accountant enters it afterwards.
     */
    record AddressChange(UUID shippingAddressId, String note, UUID evidenceUploadId, UUID evidenceMessageId) {

        /** A change of a DRAFT order's address: no consent. */
        public AddressChange(UUID shippingAddressId) {
            this(shippingAddressId, null, null, null);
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
     *         consent message that is not the customer's own); {@code ORDER_ADDRESS_CHANGE_EVIDENCE_REQUIRED} (signed
     *         contract); {@code ORDER_CANCELLED};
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
     * The messages the order's customer sent that Sales may cite as consent (AC2): in any of the customer's own
     * conversations, newest first - the window rule without a batch - and only those of conversations
     * {@code user} may read on the staff chat screen ({@link com.stockflow.order.api.ConsentMessages#customerMessages}):
     * a salesperson who may change the address but does not look after the customer is offered none, and cites an
     * uploaded file instead (BE-2 review S2-2).
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND}
     */
    List<DeliveryBatchService.ConsentMessageView> consentMessages(CurrentUser user, UUID orderId);

    /**
     * The Accountant enters the surcharge of a change made after signing (owner decision 18/12/2026): before VAT, whole
     * VND, 0 for none, once. Above 0 it is taxed as carriage at the entry day's STANDARD rate and opens the contract's
     * ADDRESS_CHANGE_FEE item, due from now. Under the order's lock; nothing else of the order moves.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND} (the order, or no such change of it);
     *         {@code ORDER_ADDRESS_CHANGE_SURCHARGE_NOT_EXPECTED} (a change made before signing);
     *         {@code ORDER_ADDRESS_CHANGE_SURCHARGE_ALREADY_ENTERED}; {@code CONTRACT_FEE_ITEMS_EXHAUSTED};
     *         {@code VALIDATION_FAILED} on the amount
     */
    SurchargeView enterSurcharge(UUID orderId, UUID changeId, BigDecimal amount, UUID by);

    /** Accounting's worklist: the changes after signing whose surcharge is still to enter, oldest first. */
    List<SurchargeView> surchargesPending(int limit);

    /**
     * An address change after signing as Accounting sees it: where to, what Sales noted, and its surcharge - null while
     * pending.
     */
    record SurchargeView(UUID changeId, UUID orderId, String orderNumber, Instant changedAt, UUID changedBy,
                         String note, OrderSummary.AddressSummary previous, OrderSummary.AddressSummary next,
                         BigDecimal surcharge, BigDecimal surchargeTaxRate, BigDecimal surchargeTaxAmount,
                         UUID feeInstallmentId, Instant surchargeEnteredAt, UUID surchargeEnteredBy) {

        /** Whether the Accountant has still to enter it; in the answer as {@code pending} (HOP-DONG-API-L6 E). */
        @com.fasterxml.jackson.annotation.JsonProperty("pending")
        public boolean pending() {
            return surchargeEnteredAt == null;
        }
    }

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
     * @param surcharge          before VAT, whole VND, 0 for none; null while the Accountant has not entered it
     * @param surchargeTaxRate   the STANDARD rate of the entry's day; null for no surcharge
     * @param surchargeTaxAmount its VAT; null for no surcharge
     * @param surchargeEnteredAt when the Accountant entered it; null while pending
     */
    record SignedChange(UUID id, OrderAddressSnapshot previous, OrderAddressSnapshot next, Instant changedAt,
                        BigDecimal surcharge, BigDecimal surchargeTaxRate, BigDecimal surchargeTaxAmount,
                        Instant surchargeEnteredAt) {

        /** A change of before the owner decision of 18/12/2026, its surcharge typed with it. */
        public SignedChange(UUID id, OrderAddressSnapshot previous, OrderAddressSnapshot next, Instant changedAt,
                            BigDecimal surcharge, BigDecimal surchargeTaxRate, BigDecimal surchargeTaxAmount) {
            this(id, previous, next, changedAt, surcharge, surchargeTaxRate, surchargeTaxAmount,
                    surcharge == null ? null : changedAt);
        }

        /** Whether the Accountant has still to enter its surcharge. */
        public boolean surchargePending() {
            return surchargeEnteredAt == null;
        }

        /** Whether the change costs the customer something, so it has a fee item and an invoice line. */
        public boolean surcharged() {
            return surcharge != null && surcharge.signum() > 0;
        }
    }
}
