package com.stockflow.order.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopPrintTerms;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.order.internal.entity.WorkshopJpaEntity;
import com.stockflow.order.internal.entity.WorkshopPrintMethodJpaEmbeddable;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** {@link WorkshopRepository} over {@code ordering.workshop}. */
@Repository
class WorkshopRepositoryAdapter implements WorkshopRepository {

    private final WorkshopJpaRepository jpa;
    private final Clock clock;

    WorkshopRepositoryAdapter(WorkshopJpaRepository jpa, Clock clock) {
        this.jpa = jpa;
        this.clock = clock;
    }

    @Override
    public Map<UUID, Workshop> findAll(Collection<UUID> ids) {
        List<UUID> asked = ids.stream().filter(Objects::nonNull).distinct().toList();
        Map<UUID, Workshop> found = new LinkedHashMap<>();
        if (!asked.isEmpty()) {
            jpa.findWithPrintMethods(asked).forEach(e -> found.put(e.getId(), toDomain(e)));
        }
        return found;
    }

    @Override
    public Map<UUID, List<Workshop>> activeOf(Collection<UUID> warehouseIds) {
        Map<UUID, List<Workshop>> found = new LinkedHashMap<>();
        warehouseIds.forEach(id -> found.put(id, new ArrayList<>()));
        if (!found.isEmpty()) {
            jpa.findOfWarehouses(found.keySet(), Workshop.Status.ACTIVE)
                    .forEach(e -> found.get(e.getWarehouseId()).add(toDomain(e)));
        }
        return found;
    }

    @Override
    public List<Workshop> search(UUID warehouseId, Workshop.Status status) {
        // The company's own workshops, a handful of rows: filtered here rather than with null query parameters.
        return jpa.findAllWithPrintMethods().stream()
                .filter(e -> warehouseId == null || warehouseId.equals(e.getWarehouseId()))
                .filter(e -> status == null || status == e.getStatus())
                .map(WorkshopRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Usage usageOf(UUID id) {
        Object[] row = jpa.usageOf(id).getFirst();
        return new Usage(((Number) row[0]).longValue(), ((Number) row[1]).longValue(), ((Number) row[2]).longValue());
    }

    @Override
    public Map<UUID, Progress> progress() {
        Map<UUID, Progress> found = new LinkedHashMap<>();
        jpa.progress().forEach(row -> found.put((UUID) row[0], new Progress(((Number) row[1]).longValue(),
                ((Number) row[2]).longValue(), ((Number) row[3]).longValue(), ((Number) row[4]).longValue(),
                ((Number) row[5]).longValue())));
        return found;
    }

    @Override
    public Workshop save(Workshop workshop) {
        WorkshopJpaEntity entity = jpa.findById(workshop.id()).orElse(null);
        if (!Objects.equals(entity == null ? null : entity.getVersion(), workshop.version())) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Workshop %s changed since it was read".formatted(workshop.code()));
        }
        if (entity == null) {
            entity = new WorkshopJpaEntity(workshop.id(), workshop.warehouseId(), workshop.code());
        }
        entity.apply(workshop, workshop.printMethods().entrySet().stream()
                .map(m -> new WorkshopPrintMethodJpaEmbeddable(m.getKey(), m.getValue().minOrderQuantity(),
                        m.getValue().leadTimeDays()))
                .toList(), clock.instant());
        try {
            return toDomain(jpa.saveAndFlush(entity));
        } catch (DataIntegrityViolationException refused) {
            throw taken(workshop, refused);
        }
    }

    /** The two rules only the database decides, two coordinators at once included. */
    private static RuntimeException taken(Workshop workshop, DataIntegrityViolationException refused) {
        String rule = refused.getCause() instanceof ConstraintViolationException c ? c.getConstraintName() : null;
        if ("uk_workshop_code".equals(rule)) {
            return new BusinessException(ErrorCode.WORKSHOP_CODE_TAKEN,
                    "A workshop with the code %s exists already".formatted(workshop.code()), refused);
        }
        if ("uk_workshop_name".equals(rule)) {
            return new BusinessException(ErrorCode.WORKSHOP_NAME_TAKEN,
                    "The warehouse has a workshop named %s already".formatted(workshop.name()), refused);
        }
        return refused;
    }

    private static Workshop toDomain(WorkshopJpaEntity e) {
        Map<UUID, WorkshopPrintTerms> methods = new LinkedHashMap<>();
        e.getPrintMethods().stream()
                .sorted(Comparator.comparing(WorkshopPrintMethodJpaEmbeddable::getPrintMethodId))
                .forEach(m -> methods.put(m.getPrintMethodId(),
                        new WorkshopPrintTerms(m.getMinOrderQuantity(), m.getLeadTimeDays())));
        return new Workshop(e.getId(), e.getWarehouseId(), e.getCode(), e.getName(), e.getManagerName(),
                e.getManagerPhone(), e.getStandardLeadDays(), e.getStatus(), methods, e.getVersion());
    }
}
