package com.stockflow.design.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.ScopeGuards;
import com.stockflow.customer.api.SalesOwnership;
import com.stockflow.design.internal.domain.ProjectStatus;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectJpaEntity;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.design.internal.repository.DesignProjectJpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * A customer's design projects as the staff pick from them (flow audit 2026-12-03 §7.5, the staff side of the quick
 * quote picker and the customer panel beside a chat): each project with its status and its approved designs - the ones
 * a quote can carry, since a quote needs the customer's own SKU, which only an approved design has - each with that SKU
 * and its preview.
 *
 * <p>Who may read it is the chat's customer-level rule (16 BR-16): whoever may act for the customer today
 * ({@link SalesOwnership#mayActFor}: the owner, the cover in force, a manager of owners, every salesperson while the
 * customer has no working owner). Anyone else, and an unknown customer, is told the customer does not exist - the
 * picker is no side door into another salesperson's customers. A portal account is refused first: {@code mayActFor}
 * lets anyone act for a customer with no owner, which must not open one customer's projects to another.</p>
 *
 * <p>Read in a fixed number of statements: the projects, their approved designs, then {@link DraftViews}' batch reads
 * of SKUs and previews (jpa-orm-review: no read per project or per design).</p>
 */
@Service
@Transactional(readOnly = true)
public class CustomerProjectsService {

    private final DesignProjectJpaRepository projects;
    private final DesignDraftJpaRepository drafts;
    private final DraftViews views;
    private final SalesOwnership ownership;
    private final Clock clock;

    CustomerProjectsService(DesignProjectJpaRepository projects, DesignDraftJpaRepository drafts, DraftViews views,
                            SalesOwnership ownership, Clock clock) {
        this.projects = projects;
        this.drafts = drafts;
        this.views = views;
        this.ownership = ownership;
        this.clock = clock;
    }

    /**
     * An approved design of the project.
     *
     * @param customerSku the customer's own SKU issued for its approved snapshot; null only while it is being issued
     */
    public record ApprovedDesign(UUID id, String name, String customerSku, String previewUrl, String productName,
                                 String variantName, Integer unitsPerCarton) {
    }

    /** A project of the customer and its approved designs, by name. */
    public record Project(UUID id, String name, String status, boolean defaultProject,
                          List<ApprovedDesign> approvedDesigns) {

        public Project {
            approvedDesigns = List.copyOf(approvedDesigns);
        }
    }

    /**
     * The customer's projects, the most recently created first; archived ones only with {@code includeArchived} (a
     * closed project's approved designs are reordered through a request, BR-23.5, so they can be asked for).
     *
     * @throws BusinessException 403 {@code FORBIDDEN} for a portal account; 404 {@code CUSTOMER_NOT_FOUND} for a
     *                           customer that does not exist or the caller may not act for
     */
    public List<Project> ofCustomer(CurrentUser user, UUID customerId, boolean includeArchived) {
        ScopeGuards.requireBackOffice(user);
        if (customerId == null || !ownership.mayActFor(user.userId(), customerId, LocalDate.now(clock))) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND);
        }
        List<DesignProjectJpaEntity> found = projects.findOfCustomer(customerId, includeArchived
                ? EnumSet.allOf(ProjectStatus.class) : EnumSet.of(ProjectStatus.ACTIVE));
        if (found.isEmpty()) {
            return List.of();
        }
        List<DesignDraftJpaEntity> approved = drafts.approvedInProjects(found.stream()
                .map(DesignProjectJpaEntity::getId).toList());
        Map<UUID, List<ApprovedDesign>> byProject = views.of(approved).stream().collect(Collectors.groupingBy(
                DesignWorkflowService.DraftView::projectId, Collectors.mapping(d -> new ApprovedDesign(d.id(), d.name(),
                        d.customerSku(), d.previewUrl(), d.productName(), d.variantName(), d.unitsPerCarton()),
                        Collectors.toList())));
        return found.stream().map(p -> new Project(p.getId(), p.getName(), p.getStatus().name(),
                p.isDefaultProject(), byProject.getOrDefault(p.getId(), List.of()))).toList();
    }
}
