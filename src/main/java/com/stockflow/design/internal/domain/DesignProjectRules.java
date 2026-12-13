package com.stockflow.design.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The rules of a design project (kltn-docs 12 §4.9-§4.11, §5.4; BR-17..BR-22; B42, B43). The table states the ones a
 * row can: a design in one project of its own customer, unmoved while it waits for review.
 */
public final class DesignProjectRules {

    /** Designs a project holds, archived ones not counted (B42). */
    public static final int MAX_DESIGNS = 20;
    /** Files a project's library holds (B43). */
    public static final int MAX_ASSETS = 30;
    /** Texts a project's library holds, counted apart from its files (FE request 2026-11-13 E-1, beyond kltn-docs). */
    public static final int MAX_TEXTS = 30;
    /**
     * A batch is at least one draft (BR-19): a design is submitted only through its project, alone or with others
     * (owner decision 2026-12-01; before, two at least, and a single one went on its own).
     */
    public static final int MIN_BATCH = 1;

    private DesignProjectRules() {
    }

    /** A project is its owner's alone (BR-17); to anyone else it does not exist. */
    public static void requireOwner(UUID actor, UUID owner) {
        if (actor == null || !actor.equals(owner)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
    }

    /**
     * A closed project takes no design, no batch, no move and no library change, and is not renamed (BR-22); a quote
     * request only over approved designs ({@link #requireQuotable}).
     */
    public static void requireActive(ProjectStatus status) {
        if (status != ProjectStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.DESIGN_PROJECT_ARCHIVED, "This design project is closed");
        }
    }

    /**
     * Whether the project's quote request may name these designs (BR-22, BR-23.5, owner decision 2026-12-01): an open
     * project asks over any design its request may name; a closed one only over approved designs - every line, the ones
     * kept as well as the ones added - since the quote request of the project is the only way left to order a closed
     * project's approved design again. A closed project has no design waiting for review and submits none, so its
     * request is ready at once.
     *
     * @param notApproved the designs the request would name that are not approved
     * @throws BusinessException 409 {@code DESIGN_PROJECT_ARCHIVED} with {@code details.designIds} for a closed project
     *         and a design not approved
     */
    public static void requireQuotable(ProjectStatus status, Collection<UUID> notApproved) {
        if (status == ProjectStatus.ACTIVE || notApproved.isEmpty()) {
            return;
        }
        throw new BusinessException(ErrorCode.DESIGN_PROJECT_ARCHIVED,
                "This design project is closed; its quote request names approved designs only", List.of(),
                Map.of("designIds", notApproved.stream().sorted().map(UUID::toString).toList()),
                "refusal.design.projectClosedApprovedOnly");
    }

    /** Room for one more design beside {@code designs} not archived (B42). */
    public static void requireRoomForDesign(long designs) {
        if (designs >= MAX_DESIGNS) {
            throw new BusinessException(ErrorCode.DESIGN_PROJECT_FULL,
                    "A design project holds at most " + MAX_DESIGNS + " designs; remove one first");
        }
    }

    /** Room for one more library file beside {@code files} (B43). */
    public static void requireRoomForAsset(long files) {
        if (files >= MAX_ASSETS) {
            throw new BusinessException(ErrorCode.DESIGN_PROJECT_LIBRARY_FULL,
                    "A design project's library holds at most " + MAX_ASSETS + " files; remove one first");
        }
    }

    /** Room for one more library text beside {@code texts}. */
    public static void requireRoomForText(long texts) {
        if (texts >= MAX_TEXTS) {
            throw new BusinessException(ErrorCode.DESIGN_PROJECT_LIBRARY_FULL,
                    "A design project's library holds at most " + MAX_TEXTS + " texts; remove one first");
        }
    }

    /**
     * Whether a design may join a project (BR-17, BR-23.4): not archived; and, when it is in another project now, not
     * waiting for review, since it then moves out of that one. A design waiting for review in no project may join:
     * no round of a project holds it. A design already in this very project is the caller's to treat as done.
     */
    public static void requireJoinable(DesignStatus status, UUID currentProject) {
        if (status == DesignStatus.ARCHIVED) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        if (currentProject != null) {
            requireNotPending(status);
        }
    }

    /**
     * A design waiting for review - for Sales or for the coordinator - does not move to another project: its round is
     * its project's (BR-17, BR-23.4; {@code tg_design_draft_project_while_pending}).
     */
    public static void requireNotPending(DesignStatus status) {
        if (status == DesignStatus.SALES_REVIEW || status == DesignStatus.PENDING_REVIEW) {
            throw new BusinessException(ErrorCode.DESIGN_PENDING_IN_PROJECT,
                    "A design waiting for review stays in its project until it is decided");
        }
    }
}
