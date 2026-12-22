package com.stockflow.design.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import jakarta.persistence.LockModeType;
import jakarta.persistence.criteria.Predicate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Spring Data repository for {@link DesignDraftJpaEntity}. {@link #lockById} and {@code findById} return any row; their
 * callers decide who may see it ({@code CustomerDesignRules.requireReader}).
 */
public interface DesignDraftJpaRepository extends BaseJpaRepository<DesignDraftJpaEntity> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from DesignDraftJpaEntity d where d.id = :id")
    Optional<DesignDraftJpaEntity> lockById(@Param("id") UUID id);

    /**
     * Whether the design is a line of its project's open quote request: what lets the sales staff read it (plan D7,
     * BR-03; 12 BR-25, where a project request names a design returned for changes too). A quote is asked only over a
     * project since 2026-12-01. Asked by a read only when that decides - a reader holding the right to read quote
     * requests, of a design that is neither theirs nor waiting for them as a reviewer.
     */
    @Query(value = "SELECT EXISTS (SELECT 1 FROM design.design_project_quote_request_line l "
            + "JOIN design.design_project_quote_request p ON p.id = l.request_id WHERE l.draft_id = :id "
            + "AND p.status = 'OPEN')", nativeQuery = true)
    boolean hasOpenQuoteRequest(@Param("id") UUID id);

    /**
     * A user's own designs in the given statuses (BR-03: a design is its owner's alone), in a design project
     * ({@code inProject} true), in none (false) or either (null). A specification so that an absent filter binds no
     * parameter: the storefront asks for the designs a project may still take, and a page filtered after it was cut
     * would come back short with a total that counted the rest.
     */
    static Specification<DesignDraftJpaEntity> ownedBy(UUID userId, Collection<DesignStatus> statuses,
                                                       Boolean inProject) {
        return (root, query, cb) -> {
            List<Predicate> where = new ArrayList<>();
            where.add(cb.equal(root.get("ownerUserId"), userId));
            where.add(root.get("status").in(statuses));
            if (inProject != null) {
                where.add(inProject ? cb.isNotNull(root.get("projectId")) : cb.isNull(root.get("projectId")));
            }
            return cb.and(where.toArray(Predicate[]::new));
        };
    }

    /**
     * A draft a reviewer sent back for changes: a DRAFT that carries a review decision ({@code reviewed_at}) - the rule
     * {@code DraftViews.lastReturns} reads a return by. Combined with {@link #ownedBy} for the customer's to-do list.
     */
    static Specification<DesignDraftJpaEntity> returnedForChanges() {
        return (root, query, cb) -> cb.and(cb.equal(root.get("status"), DesignStatus.DRAFT),
                cb.isNotNull(root.get("reviewedAt")));
    }

    /**
     * The coordinator's queue (kltn-docs 12 §4.4): customers' designs submitted on their own and waiting for review,
     * the one touched last first (SORT-COL-0303: the longest waiting is no longer first). A design waiting in a project's review round is that round's, one item of the queue
     * of rounds (§4.10).
     */
    @Query(value = "select d from DesignDraftJpaEntity d where d.templateId is not null and "
            + "d.status = com.stockflow.design.internal.domain.DesignStatus.PENDING_REVIEW and not exists ("
            + "select 1 from DesignReviewRoundDesignJpaEntity m where m.draftId = d.id and m.outcome is null) "
            + "order by coalesce(d.lastModifiedAt, d.createdAt) desc, d.id desc",
            countQuery = "select count(d) from DesignDraftJpaEntity d where d.templateId is not null and "
            + "d.status = com.stockflow.design.internal.domain.DesignStatus.PENDING_REVIEW and not exists ("
            + "select 1 from DesignReviewRoundDesignJpaEntity m where m.draftId = d.id and m.outcome is null)")
    Page<DesignDraftJpaEntity> reviewQueue(Pageable pageable);

    /** How many designs wait for review on a template. */
    interface PendingOn {
        UUID getTemplateId();

        long getPending();
    }

    /**
     * The designs waiting for review - for Sales or for the coordinator (design-3d-print plan §11.2 rule 7: an edit
     * outdates the files of both alike) - on each of {@code templateIds}, in one grouped count; none, no row.
     */
    @Query("select d.templateId as templateId, count(d) as pending from DesignDraftJpaEntity d "
            + "where d.templateId in :templateIds "
            + "and d.status in (com.stockflow.design.internal.domain.DesignStatus.SALES_REVIEW, "
            + "com.stockflow.design.internal.domain.DesignStatus.PENDING_REVIEW) group by d.templateId")
    java.util.List<PendingOn> pendingReviewsOn(@Param("templateIds") Collection<UUID> templateIds);

    /** How many designs chose a print method, and how many of those wait for Sales or the coordinator. */
    interface MethodUsage {
        String getMethodCode();

        long getDesigns();

        long getPending();
    }

    /**
     * The designs, archived ones aside, that chose each of {@code methodCodes} and, of those, the ones waiting for
     * Sales or the coordinator ({@code product :: spi PrintMethodDesigns}); in one grouped count, no row for a method
     * no design chose.
     */
    @Query("select d.printMethodCode as methodCode, count(d) as designs, "
            + "sum(case when d.status in (com.stockflow.design.internal.domain.DesignStatus.SALES_REVIEW, "
            + "com.stockflow.design.internal.domain.DesignStatus.PENDING_REVIEW) then 1L else 0L end) as pending "
            + "from DesignDraftJpaEntity d where d.printMethodCode in :methodCodes "
            + "and d.status <> com.stockflow.design.internal.domain.DesignStatus.ARCHIVED group by d.printMethodCode")
    java.util.List<MethodUsage> printMethodUsage(@Param("methodCodes") Collection<String> methodCodes);

    /** A project's designs, archived ones aside, the oldest first: the project's view, side by side (§4.9 step 30). */
    @Query("select d from DesignDraftJpaEntity d where d.projectId = :projectId "
            + "and d.status <> com.stockflow.design.internal.domain.DesignStatus.ARCHIVED order by d.createdAt, d.id")
    java.util.List<DesignDraftJpaEntity> inProject(@Param("projectId") UUID projectId);

    /**
     * A project's designs, archived ones aside, locked in id order - the order a batch locks them in - so that closing
     * the project sees every submission that committed before it (BR-22).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from DesignDraftJpaEntity d where d.projectId = :projectId "
            + "and d.status <> com.stockflow.design.internal.domain.DesignStatus.ARCHIVED order by d.id")
    java.util.List<DesignDraftJpaEntity> lockInProject(@Param("projectId") UUID projectId);

    /** What the 20-design limit counts (B42): a project's designs, archived ones aside. */
    @Query("select count(d) from DesignDraftJpaEntity d where d.projectId = :projectId "
            + "and d.status <> com.stockflow.design.internal.domain.DesignStatus.ARCHIVED")
    long countInProject(@Param("projectId") UUID projectId);

    /** One project's design count, archived designs aside. */
    interface ProjectCount {
        UUID getProjectId();

        long getDesigns();

        /** Of those, the approved ones: the project picker's "x approved" (flow audit 2026-12-03 §3.4). */
        long getApproved();
    }

    /** {@link #countInProject} of each of {@code projectIds}, for a page of projects; a project with none is absent. */
    @Query("select d.projectId as projectId, count(d) as designs, "
            + "sum(case when d.status = com.stockflow.design.internal.domain.DesignStatus.APPROVED then 1L else 0L end) "
            + "as approved from DesignDraftJpaEntity d "
            + "where d.projectId in :projectIds "
            + "and d.status <> com.stockflow.design.internal.domain.DesignStatus.ARCHIVED group by d.projectId")
    java.util.List<ProjectCount> countInProjects(@Param("projectIds") Collection<UUID> projectIds);

    /** A project's approved designs, by name: what its customer may ask a quote for now (flow audit 2026-12-03 §3.4). */
    @Query("select d from DesignDraftJpaEntity d where d.projectId = :projectId "
            + "and d.status = com.stockflow.design.internal.domain.DesignStatus.APPROVED order by d.name, d.id")
    java.util.List<DesignDraftJpaEntity> approvedInProject(@Param("projectId") UUID projectId);

    /** {@link #approvedInProject} for several projects at once, by name within each. */
    @Query("select d from DesignDraftJpaEntity d where d.projectId in :projectIds "
            + "and d.status = com.stockflow.design.internal.domain.DesignStatus.APPROVED order by d.name, d.id")
    java.util.List<DesignDraftJpaEntity> approvedInProjects(@Param("projectIds") Collection<UUID> projectIds);

    /** The project a design is in now, read from the table rather than from what this transaction loaded. */
    @Query("select d.projectId from DesignDraftJpaEntity d where d.id = :id")
    UUID projectIdOf(@Param("id") UUID id);

    /** What the draft limit counts (B37). */
    long countByCustomerIdAndStatus(UUID customerId, DesignStatus status);

    /**
     * Serialises the transactions that start a draft for one customer until they end, so two tabs creating at once
     * cannot both see 49 drafts and make 51. Wrapped in a sub-select because {@code pg_advisory_xact_lock} returns
     * {@code void}.
     */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))) AS locked",
            nativeQuery = true)
    Integer lockCustomerDrafts(@Param("key") String key);
}
