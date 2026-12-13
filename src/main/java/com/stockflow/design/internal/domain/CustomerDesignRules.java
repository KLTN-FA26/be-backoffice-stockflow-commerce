package com.stockflow.design.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * The rules of a design a customer makes on their own (kltn-docs 12 BR-01, BR-03, BR-16, B37).
 */
public final class CustomerDesignRules {

    /** Drafts a customer may hold at once (B37). Approved, pending and archived designs do not count. */
    public static final int MAX_DRAFTS = 50;

    private CustomerDesignRules() {
    }

    /**
     * Only its owner sees a customer's design while it is theirs alone, and nobody sees an archived one (BR-03, B38):
     * anyone else is answered as if it did not exist, so a design's id tells them nothing.
     */
    public static void requireOwner(UUID actor, UUID owner, DesignStatus status) {
        if (actor == null || !actor.equals(owner) || status == DesignStatus.ARCHIVED) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
    }

    /**
     * Who reads a design (BR-03, B38, plan D7): its owner, while it is not archived; someone who may review designs,
     * while a customer's design waits for review or once it is approved; someone who reads quote requests, while a
     * customer's design waits for review or is approved and its project's open quote request names it - the sales
     * staff answering it (kltn-docs 16 §4.2); and someone who may read the Sales review, for a customer they act for
     * ({@link DesignReadRights#salesReach}), while the design waits for Sales or for the coordinator, or once it was
     * approved through the Sales step - the designs their round screen shows (design-3d-print plan §11).
     * A returned design is a draft again, its owner's alone, even with its request still open (B40). Anyone else is
     * answered as if it did not exist.
     *
     * @param customerId       the design's customer, whom a Sales reader must act for
     * @param customerDesign   whether the design was started by a customer on a template
     * @param rights           what the reader holds beyond ownership
     * @param quoteRequestOpen whether the design is on its project's open quote request; asked only when that decides
     * @param forwardedBySales whether Sales forwarded the design in a review round; asked only when that decides
     */
    @SuppressWarnings("java:S107")
    public static void requireReader(UUID actor, UUID owner, UUID customerId, DesignStatus status,
                                     boolean customerDesign, DesignReadRights rights, BooleanSupplier quoteRequestOpen,
                                     BooleanSupplier forwardedBySales) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        boolean owns = actor.equals(owner) && status != DesignStatus.ARCHIVED;
        // BR-03 (kltn-docs 12 §6): a reviewer reads a customer's design while it waits for review, and keeps reading it
        // once approved - the Production Coordinator looks an approved design up to raise its production order.
        boolean reviews = rights.reviewer() && customerDesign
                && (status == DesignStatus.PENDING_REVIEW || status == DesignStatus.APPROVED);
        // Plan §11: Sales read a design of a customer they act for from its submission until the coordinator decides
        // it, and the approved designs their rounds show.
        boolean sells = !owns && !reviews && rights.sales() && customerDesign
                && (status == DesignStatus.SALES_REVIEW || status == DesignStatus.PENDING_REVIEW
                    || status == DesignStatus.APPROVED)
                && rights.salesFor(customerId)
                && (status != DesignStatus.APPROVED || forwardedBySales.getAsBoolean());
        boolean quotes = !owns && !reviews && !sells && rights.quotes() && customerDesign
                && (status == DesignStatus.SALES_REVIEW || status == DesignStatus.PENDING_REVIEW
                    || status == DesignStatus.APPROVED)
                && quoteRequestOpen.getAsBoolean();
        if (!owns && !reviews && !sells && !quotes) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
    }

    /**
     * {@link #requireReader(UUID, UUID, UUID, DesignStatus, boolean, DesignReadRights, BooleanSupplier,
     * BooleanSupplier)} for a reader whose Sales right does not matter: with no customer named, no Sales reach covers
     * the design.
     */
    public static void requireReader(UUID actor, UUID owner, DesignStatus status, boolean customerDesign,
                                     DesignReadRights rights, BooleanSupplier quoteRequestOpen) {
        requireReader(actor, owner, null, status, customerDesign, rights, quoteRequestOpen, () -> false);
    }

    /** Only a draft is renamed, laid out or deleted (§4.1, BR-07, BR-08, BR-16). */
    public static void requireDraft(DesignStatus status) {
        if (status != DesignStatus.DRAFT) {
            throw new BusinessException(ErrorCode.DESIGN_NOT_DRAFT,
                    "This design is " + status + "; only a draft can be changed").localized("refusal.design.notDraft", status);
        }
    }

    /** A customer starting another draft while already holding {@code drafts} of them. */
    public static void requireRoomForDraft(long drafts) {
        if (drafts >= MAX_DRAFTS) {
            throw new BusinessException(ErrorCode.DESIGN_DRAFT_LIMIT_REACHED,
                    "A customer holds at most " + MAX_DRAFTS + " drafts; delete one first").localized("refusal.design.draftLimit", MAX_DRAFTS);
        }
    }
}
