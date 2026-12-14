package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * One decision Sales recorded on a delivery failure case (kltn-docs 17 §4.15 steps 63-66, §5.7; GT-1 ... GT-9, GT-30;
 * P1a D1). A case may take several: a redelivery that fails again brings the same case back to Sales (GT-30), and a
 * decision withdrawn before its release is followed by another. Each is kept as it was made - whose fault Sales found
 * and on what basis, the direction, the fee and its VAT, who decided and whether on the Sales owner's behalf - because
 * the customer is held to it: the fee falls due the moment it is decided (15 BR-35). Only its withdrawal and the
 * shipment that carried the goods again are written later. {@code ordering.delivery_failure_decision} and its trigger
 * say every rule again.
 *
 * @param feeNet         the redelivery fee Sales entered, before VAT, whole dong, 0 or more (redeliveries only)
 * @param feeTaxRate     the STANDARD VAT rate of the decision day; null with no fee
 * @param feeInstallmentId the FAILED_TRIP_FEE item opened for it at the decision; null with no fee
 */
public record DeliveryFailureDecision(UUID id, int seq, Kind kind, FaultGroup faultGroup, String basisNote,
                                      DeliveryFailureCase.TerminationBasis terminationBasis, UUID travelsWithBatchId,
                                      UUID addressAmendmentId, BigDecimal cancellationFee, String cancellationFeeBearer,
                                      BigDecimal feeNet, BigDecimal feeTaxRate, BigDecimal feeTax,
                                      UUID feeInstallmentId, UUID redeliveryShipmentId, UUID decidedBy,
                                      Instant decidedAt, boolean onBehalf, Instant withdrawnAt, UUID withdrawnBy,
                                      String withdrawnReason) {

    /** The five directions of 17 §4.15 step 64. */
    public enum Kind {
        /** Deliver again on a trip of its own (always offered: q2). */
        REDELIVER_SEPARATE,
        /** Deliver again with the order's next batch, released with it (BR-42). */
        REDELIVER_WITH_NEXT_BATCH,
        /** Deliver again, on a trip of its own, to the address of an amendment already in force. */
        REDELIVER_NEW_ADDRESS,
        /** Keep the goods until the customer names a day (GT-6): the case waits, with no deadline. */
        HOLD_FOR_CUSTOMER,
        /** End what was not delivered (GT-7): AGREED at any time, NOTICE only once the answer period passed. */
        TERMINATE;

        /** Whether the goods are delivered again - which waits for them to be back in the warehouse (GT-3). */
        public boolean redelivers() {
            return this == REDELIVER_SEPARATE || this == REDELIVER_WITH_NEXT_BATCH || this == REDELIVER_NEW_ADDRESS;
        }

        /** How the warehouse carries a redelivery out: alone, or with the next batch. */
        public RedeliveryMode mode() {
            return switch (this) {
                case REDELIVER_SEPARATE, REDELIVER_NEW_ADDRESS -> RedeliveryMode.OWN_TRIP;
                case REDELIVER_WITH_NEXT_BATCH -> RedeliveryMode.WITH_NEXT_BATCH;
                default -> throw new IllegalStateException(name() + " delivers nothing again");
            };
        }
    }

    /** Whose fault Sales found the failure was (GT-1): what may be decided, and whether a fee may be charged. */
    public enum FaultGroup { CUSTOMER, SELLER }

    public DeliveryFailureDecision {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(faultGroup, "faultGroup");
        Objects.requireNonNull(decidedBy, "decidedBy");
        Objects.requireNonNull(decidedAt, "decidedAt");
        if (seq < 1) {
            throw new IllegalArgumentException("A decision is numbered from 1");
        }
        feeNet = feeNet == null ? BigDecimal.ZERO : feeNet;
        feeTax = feeTax == null ? BigDecimal.ZERO : feeTax;
        if (withdrawnBy != null && withdrawnAt == null) {
            throw new IllegalArgumentException("A withdrawal names when; by whom, unless the system withdrew it");
        }
    }

    /**
     * What may be decided now (17 §4.15 step 64, GT-3, GT-6, GT-7; contract {@code allowedDecisions}): a redelivery only
     * once the goods are back in the warehouse; with the next batch only while there is one it may ride with; holding
     * the goods and terminating only for the customer's fault - a seller's fault is put right by delivering again.
     *
     * @param faultGroup  null before Sales said whose fault it was: everything the facts allow
     * @param goodsBack   the shipment's goods were received back on a return receipt
     * @param nextBatch   a later batch of the order may take the goods along now
     */
    public static Set<Kind> allowed(FaultGroup faultGroup, boolean goodsBack, boolean nextBatch) {
        Set<Kind> allowed = EnumSet.noneOf(Kind.class);
        if (goodsBack) {
            allowed.add(Kind.REDELIVER_SEPARATE);
            allowed.add(Kind.REDELIVER_NEW_ADDRESS);
            if (nextBatch) {
                allowed.add(Kind.REDELIVER_WITH_NEXT_BATCH);
            }
        }
        if (faultGroup != FaultGroup.SELLER) {
            allowed.add(Kind.HOLD_FOR_CUSTOMER);
            allowed.add(Kind.TERMINATE);
        }
        return allowed;
    }

    /**
     * Refuses {@code kind} when the facts do not allow it ({@link #allowed}): {@code DELIVERY_FAILURE_GOODS_NOT_RECEIVED}
     * for a redelivery before the goods are back, {@code DELIVERY_FAILURE_DECISION_NOT_ALLOWED} otherwise, naming what is
     * allowed ({@code details.allowed}).
     */
    public static void requireAllowed(Kind kind, FaultGroup faultGroup, boolean goodsBack, boolean nextBatch) {
        Set<Kind> allowed = allowed(faultGroup, goodsBack, nextBatch);
        if (allowed.contains(kind)) {
            return;
        }
        if (kind.redelivers() && !goodsBack) {
            throw new BusinessException(ErrorCode.DELIVERY_FAILURE_GOODS_NOT_RECEIVED, "The goods of the shipment are "
                    + "not back in the warehouse yet; they are delivered again once their return receipt is confirmed");
        }
        throw new BusinessException(ErrorCode.DELIVERY_FAILURE_DECISION_NOT_ALLOWED, ("%s is not open to a %s fault "
                + "with the goods %s back%s").formatted(kind, faultGroup, goodsBack ? "" : "not",
                kind == Kind.REDELIVER_WITH_NEXT_BATCH ? " and no batch to ride with" : ""), List.of(),
                java.util.Map.of("allowed", allowed.stream().map(Enum::name).sorted().toList()));
    }

    /** Whether it still stands: not withdrawn. */
    public boolean inForce() {
        return withdrawnAt == null;
    }

    /** Whether a fee item was opened for it. */
    public boolean charged() {
        return feeNet.signum() > 0;
    }

    /**
     * GT-44 (owner 14/12/2026): its fee item was cancelled when Sales withdrew it - never invoiced, what was paid payable
     * to the customer. A decision the system withdrew (its ride left without it: {@code withdrawnBy} null) keeps its fee.
     */
    public boolean feeCancelled() {
        return charged() && withdrawnAt != null && withdrawnBy != null;
    }

    /** The fee with its VAT: what its item owes. */
    public BigDecimal feeGross() {
        return feeNet.add(feeTax);
    }

    /** Withdrawn, why, at {@code at}: by Sales, or by the system ({@code by} null) when its ride left without it. */
    public DeliveryFailureDecision withdrawn(String reason, UUID by, Instant at) {
        if (!inForce()) {
            throw new IllegalStateException("Decision " + id + " was withdrawn already");
        }
        return new DeliveryFailureDecision(id, seq, kind, faultGroup, basisNote, terminationBasis, travelsWithBatchId,
                addressAmendmentId, cancellationFee, cancellationFeeBearer, feeNet, feeTaxRate, feeTax,
                feeInstallmentId, redeliveryShipmentId, decidedBy, decidedAt, onBehalf,
                Objects.requireNonNull(at, "at"), by, Objects.requireNonNull(reason, "reason"));
    }

    /** Carried out: the goods left again on {@code shipment}. */
    public DeliveryFailureDecision carriedBy(UUID shipment) {
        if (!kind.redelivers() || redeliveryShipmentId != null) {
            throw new IllegalStateException("Decision " + id + " carries no redelivery, or was carried out already");
        }
        return new DeliveryFailureDecision(id, seq, kind, faultGroup, basisNote, terminationBasis, travelsWithBatchId,
                addressAmendmentId, cancellationFee, cancellationFeeBearer, feeNet, feeTaxRate, feeTax,
                feeInstallmentId, Objects.requireNonNull(shipment, "shipment"), decidedBy, decidedAt, onBehalf,
                withdrawnAt, withdrawnBy, withdrawnReason);
    }
}
