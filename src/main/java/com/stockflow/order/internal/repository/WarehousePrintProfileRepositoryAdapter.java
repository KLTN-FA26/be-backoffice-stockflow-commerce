package com.stockflow.order.internal.repository;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.WarehousePrintProfile;
import com.stockflow.order.internal.domain.WarehousePrintProfileRepository;
import com.stockflow.order.internal.domain.WarehousePrintTerms;
import com.stockflow.order.internal.entity.WarehousePrintMethodJpaEmbeddable;
import com.stockflow.order.internal.entity.WarehousePrintProfileJpaEntity;
import org.springframework.stereotype.Repository;

import java.time.Clock;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** {@link WarehousePrintProfileRepository} over {@code ordering.warehouse_print_profile}. */
@Repository
class WarehousePrintProfileRepositoryAdapter implements WarehousePrintProfileRepository {

    private final WarehousePrintProfileJpaRepository jpa;
    private final Clock clock;

    WarehousePrintProfileRepositoryAdapter(WarehousePrintProfileJpaRepository jpa, Clock clock) {
        this.jpa = jpa;
        this.clock = clock;
    }

    @Override
    public Map<UUID, WarehousePrintProfile> of(Collection<UUID> warehouseIds) {
        Map<UUID, WarehousePrintProfile> found = new LinkedHashMap<>();
        warehouseIds.forEach(id -> found.put(id, WarehousePrintProfile.none(id)));
        if (!found.isEmpty()) {
            jpa.findWithPrintMethods(found.keySet()).forEach(e -> found.put(e.getId(), toDomain(e)));
        }
        return found;
    }

    @Override
    public WarehousePrintProfile save(WarehousePrintProfile profile) {
        WarehousePrintProfileJpaEntity entity = jpa.findById(profile.warehouseId()).orElse(null);
        if (!Objects.equals(entity == null ? null : entity.getVersion(), profile.version())) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "What warehouse %s prints changed since it was read".formatted(profile.warehouseId()));
        }
        if (entity == null) {
            entity = new WarehousePrintProfileJpaEntity(profile.warehouseId());
        }
        entity.declare(profile.standardLeadDays(), profile.printMethods().entrySet().stream()
                .map(m -> new WarehousePrintMethodJpaEmbeddable(m.getKey(), m.getValue().minOrderQuantity(),
                        m.getValue().leadTimeDays()))
                .toList(), clock.instant());
        return toDomain(jpa.saveAndFlush(entity));
    }

    private static WarehousePrintProfile toDomain(WarehousePrintProfileJpaEntity e) {
        Map<UUID, WarehousePrintTerms> methods = new LinkedHashMap<>();
        e.getPrintMethods().stream()
                .sorted(Comparator.comparing(WarehousePrintMethodJpaEmbeddable::getPrintMethodId))
                .forEach(m -> methods.put(m.getPrintMethodId(),
                        new WarehousePrintTerms(m.getMinOrderQuantity(), m.getLeadTimeDays())));
        return new WarehousePrintProfile(e.getId(), e.getStandardLeadDays(), methods, e.getVersion());
    }
}
