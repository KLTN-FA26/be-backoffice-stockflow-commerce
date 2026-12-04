package com.stockflow.design.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.QuoteRequestStatus;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectQuoteRequestJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectQuoteRequestLineJpaEntity;
import jakarta.persistence.criteria.Predicate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Spring Data repository for {@link DesignProjectQuoteRequestJpaEntity}; callers decide who may see a request. */
public interface DesignProjectQuoteRequestJpaRepository extends BaseJpaRepository<DesignProjectQuoteRequestJpaEntity> {

    /**
     * The project's open request for one delivery address key, if any (at most one:
     * {@code uk_design_project_quote_request_open_address}). Read under the project's lock, which every writer of its
     * requests takes first.
     */
    @Query("select r from DesignProjectQuoteRequestJpaEntity r where r.projectId = :projectId "
            + "and r.addressKey = :addressKey "
            + "and r.status = com.stockflow.design.internal.domain.QuoteRequestStatus.OPEN " + ORDINARY)
    Optional<DesignProjectQuoteRequestJpaEntity> findOpen(@Param("projectId") UUID projectId,
                                                          @Param("addressKey") UUID addressKey);

    /**
     * An open request that is not a merge ask waiting (flow audit 2026-12-03 §4.1): the ordinary request of its address,
     * as {@code uk_design_project_quote_request_open_address} counts them.
     */
    String ORDINARY = "and (r.mergeQuoteId is null or r.mergeOutcome is not null)";

    /**
     * The merge ask waiting on {@code quoteId}, if any (at most one: {@code uk_design_project_quote_request_merge_pending}).
     */
    @Query("select r from DesignProjectQuoteRequestJpaEntity r where r.mergeQuoteId = :quoteId and r.mergeOutcome is null "
            + "and r.status = com.stockflow.design.internal.domain.QuoteRequestStatus.OPEN")
    Optional<DesignProjectQuoteRequestJpaEntity> findPendingMerge(@Param("quoteId") UUID quoteId);

    /** The merge asks waiting on any of {@code quoteIds}, in id order. */
    @Query("select r from DesignProjectQuoteRequestJpaEntity r where r.mergeQuoteId in :quoteIds "
            + "and r.mergeOutcome is null "
            + "and r.status = com.stockflow.design.internal.domain.QuoteRequestStatus.OPEN order by r.id")
    List<DesignProjectQuoteRequestJpaEntity> findPendingMerges(@Param("quoteIds") java.util.Collection<UUID> quoteIds);

    /** The merge asks of the project still waiting for Sales (audit 2026-12-04, item 12), in id order. */
    @Query("select r from DesignProjectQuoteRequestJpaEntity r where r.projectId = :projectId "
            + "and r.mergeQuoteId is not null and r.mergeOutcome is null "
            + "and r.status = com.stockflow.design.internal.domain.QuoteRequestStatus.OPEN order by r.id")
    List<DesignProjectQuoteRequestJpaEntity> findPendingMergesOf(@Param("projectId") UUID projectId);

    /** Every ordinary open request of the project - one per delivery address (flow audit 2026-12-03 §3) - in id order. */
    @Query("select r from DesignProjectQuoteRequestJpaEntity r where r.projectId = :projectId "
            + "and r.status = com.stockflow.design.internal.domain.QuoteRequestStatus.OPEN " + ORDINARY
            + " order by r.id")
    List<DesignProjectQuoteRequestJpaEntity> findOpenOf(@Param("projectId") UUID projectId);

    /**
     * The open requests whose lines name the design, in id order: one per delivery address of its project at most.
     * Read before they are locked, and checked again under the lock.
     */
    @Query(value = "select r.*, coalesce(r.last_modified_at, r.created_at) as \"modifiedOrCreatedAt\" "
            + "from design.design_project_quote_request r "
            + "join design.design_project_quote_request_line l on l.request_id = r.id "
            + "where l.draft_id = :designId and r.status = 'OPEN' order by r.id", nativeQuery = true)
    List<DesignProjectQuoteRequestJpaEntity> findOpenContaining(@Param("designId") UUID designId);

    /**
     * The designs of the request not approved yet, read from the database as committed now - not from the entities this
     * transaction holds - so that, of two approvals of a request's last two designs queued on its lock, the second sees
     * the first's and only it finds none left (12 BR-25: Sales are told once).
     */
    @Query(value = "select l.draft_id from design.design_project_quote_request_line l "
            + "join design.design_draft d on d.id = l.draft_id "
            + "where l.request_id = :requestId and d.status <> 'APPROVED' order by l.draft_id", nativeQuery = true)
    List<UUID> unapprovedDesigns(@Param("requestId") UUID requestId);

    /** A project's quote requests, the newest first. */
    List<DesignProjectQuoteRequestJpaEntity> findByProjectIdOrderByCreatedAtDescIdDesc(UUID projectId);

    /**
     * The sales staff's list: every customer's requests or one customer's - the project's, read in the design schema
     * itself - in any status or one. A specification rather than {@code (:x is null or ...)}: an absent filter then
     * binds no parameter, whose type PostgreSQL could not infer, and the page's count is taken after the filter.
     */
    static Specification<DesignProjectQuoteRequestJpaEntity> listed(UUID customerId, QuoteRequestStatus status) {
        return listed(customerId, status, null, null, null);
    }

    /** {@link #listed(UUID, QuoteRequestStatus, java.util.Collection, Boolean, UUID)} of every project. */
    static Specification<DesignProjectQuoteRequestJpaEntity> listed(UUID customerId, QuoteRequestStatus status,
                                                                    java.util.Collection<UUID> customerIds,
                                                                    Boolean ready) {
        return listed(customerId, status, customerIds, ready, null);
    }

    /**
     * The same, also kept to the projects of one of {@code customerIds} when it is not null (role screens Q-4: the
     * customers the caller answers for, ids from {@code customer :: api} matched in this schema; never empty: a caller
     * who answers for no customer is answered without a read, and an empty set is refused here) and, {@code ready} not
     * null, to the requests every design of which is APPROVED (true: {@code approvedCount ==
     * lineCount}, Sales can quote it now) or not (false: one still waits for its design). Read from the designs as
     * they are now, as the list reads its {@code approvedCount}.
     */
    static Specification<DesignProjectQuoteRequestJpaEntity> listed(UUID customerId, QuoteRequestStatus status,
                                                                    java.util.Collection<UUID> customerIds,
                                                                    Boolean ready, UUID projectId) {
        return (root, query, cb) -> {
            List<Predicate> where = new ArrayList<>();
            if (status != null) {
                where.add(cb.equal(root.get("status"), status));
            }
            if (projectId != null) {
                where.add(cb.equal(root.get("projectId"), projectId));
            }
            if (customerId != null) {
                var projects = query.subquery(UUID.class);
                var project = projects.from(DesignProjectJpaEntity.class);
                projects.select(project.get("id")).where(cb.equal(project.get("customerId"), customerId));
                where.add(root.get("projectId").in(projects));
            }
            if (customerIds != null) {
                if (customerIds.isEmpty()) {
                    throw new IllegalArgumentException(
                            "No customer to list: a caller who answers for none is answered without a read");
                }
                var projects = query.subquery(UUID.class);
                var project = projects.from(DesignProjectJpaEntity.class);
                projects.select(project.get("id")).where(project.get("customerId").in(customerIds));
                where.add(root.get("projectId").in(projects));
            }
            if (ready != null) {
                // A line whose design is not approved: none means every line is (approvedCount == lineCount).
                var waiting = query.subquery(Integer.class);
                var line = waiting.from(DesignProjectQuoteRequestLineJpaEntity.class);
                var design = waiting.from(DesignDraftJpaEntity.class);
                waiting.select(cb.literal(1)).where(cb.equal(line.get("requestId"), root.get("id")),
                        cb.equal(line.get("draftId"), design.get("id")),
                        cb.notEqual(design.get("status"), DesignStatus.APPROVED));
                where.add(ready ? cb.not(cb.exists(waiting)) : cb.exists(waiting));
            }
            return cb.and(where.toArray(Predicate[]::new));
        };
    }
}
