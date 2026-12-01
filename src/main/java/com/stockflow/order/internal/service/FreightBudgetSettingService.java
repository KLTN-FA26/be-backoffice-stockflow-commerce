package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.FreightBudgetSettings;
import com.stockflow.order.internal.domain.FreightBudgetSetting;
import com.stockflow.order.internal.entity.FreightBudgetSettingChangeJpaEntity;
import com.stockflow.order.internal.entity.FreightBudgetSettingJpaEntity;
import com.stockflow.order.internal.repository.FreightBudgetSettingChangeJpaRepository;
import com.stockflow.order.internal.repository.FreightBudgetSettingJpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The vehicle budget parameters (VC-4, VC-12, VC-14; HOP-DONG-API §3.2 S1-S3): the Sales Manager keeps the contingency
 * and the overrun threshold, Sales read them, and every change that moves a value is logged with who and why. Who
 * keeps a parameter is not who uses it: the permission says so (VC-14), not this class.
 *
 * <p>An update locks the one row first ({@code SELECT ... FOR UPDATE}), then compares the version the screen read, then
 * writes the row and one log row, in one transaction. Two managers saving at once therefore queue on the row and the
 * second is refused with {@code OPTIMISTIC_LOCK}, instead of both logging a change from the same "before". A save that
 * changes nothing writes nothing and answers the values as they are (HOP-DONG-API §3.2).</p>
 */
@Service
public class FreightBudgetSettingService implements FreightBudgetSettings {

    private final FreightBudgetSettingJpaRepository settings;
    private final FreightBudgetSettingChangeJpaRepository changes;
    private final IdentityService identity;
    private final Clock clock;

    FreightBudgetSettingService(FreightBudgetSettingJpaRepository settings,
                                FreightBudgetSettingChangeJpaRepository changes, IdentityService identity,
                                Clock clock) {
        this.settings = settings;
        this.changes = changes;
        this.identity = identity;
        this.clock = clock;
    }

    /**
     * The values in force, as the screen shows them.
     *
     * @param updatedAt     when they last changed; null while they are the seeded defaults
     * @param updatedByName who changed them last; null while they are the seeded defaults
     */
    public record View(BigDecimal contingencyPercent, BigDecimal overrunThresholdPercent, long version,
                       Instant updatedAt, UUID updatedBy, String updatedByName) {
    }

    /** One logged change. */
    public record ChangeView(UUID id, Instant changedAt, UUID changedById, String changedByName,
                             BigDecimal contingencyBefore, BigDecimal contingencyAfter, BigDecimal thresholdBefore,
                             BigDecimal thresholdAfter, String note) {
    }

    @Override
    @Transactional(readOnly = true)
    public Current current() {
        FreightBudgetSettingJpaEntity row = single(settings.findSingle());
        return new Current(row.getContingencyPercent(), row.getOverrunThresholdPercent(), row.getVersion());
    }

    /** S1. */
    @Transactional(readOnly = true)
    public View view() {
        return view(single(settings.findSingle()));
    }

    /**
     * S2: the new values, logged when they move.
     *
     * @param expectedVersion the version the screen read
     * @param note            why, optional (blank counts as none)
     * @param actor           who changes them; recorded on the row and the log
     * @throws BusinessException {@code VALIDATION_FAILED} (a value outside 0..100 or with more than two decimals, a
     *         note above 500 characters); {@code OPTIMISTIC_LOCK} when someone saved since {@code expectedVersion}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "freight-budget-setting")
    public View update(long expectedVersion, BigDecimal contingencyPercent, BigDecimal overrunThresholdPercent,
                       String note, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        FreightBudgetSettingJpaEntity row = single(settings.lockSingle());
        if (row.getVersion() != expectedVersion) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK);
        }
        FreightBudgetSetting current = new FreightBudgetSetting(row.getContingencyPercent(),
                row.getOverrunThresholdPercent());
        Optional<FreightBudgetSetting.Change> change = current.change(contingencyPercent, overrunThresholdPercent,
                note);
        if (change.isEmpty()) {
            return view(row);
        }
        FreightBudgetSetting after = change.get().after();
        row.apply(after.contingencyPercent(), after.overrunThresholdPercent(), actor);
        // Flushed now so the answer carries the version the next save must name.
        FreightBudgetSettingJpaEntity saved = settings.saveAndFlush(row);
        changes.save(new FreightBudgetSettingChangeJpaEntity(Identifiers.newId(), clock.instant(), actor,
                current.contingencyPercent(), after.contingencyPercent(), current.overrunThresholdPercent(),
                after.overrunThresholdPercent(), change.get().note()));
        return view(saved);
    }

    /** S3: the log, newest first. */
    @Transactional(readOnly = true)
    public Page<ChangeView> changes(int page, int size) {
        Page<FreightBudgetSettingChangeJpaEntity> found = changes.findAllByOrderByChangedAtDescIdDesc(
                Pages.of(page, size));
        Set<UUID> people = found.getContent().stream().map(FreightBudgetSettingChangeJpaEntity::getChangedBy)
                .collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        return found.map(c -> new ChangeView(c.getId(), c.getChangedAt(), c.getChangedBy(),
                names.get(c.getChangedBy()), c.getContingencyBefore(), c.getContingencyAfter(),
                c.getThresholdBefore(), c.getThresholdAfter(), c.getNote()));
    }

    private View view(FreightBudgetSettingJpaEntity row) {
        UUID by = row.getUpdatedBy();
        String name = by == null ? null : identity.displayNames(Set.of(by)).get(by);
        return new View(row.getContingencyPercent(), row.getOverrunThresholdPercent(), row.getVersion(),
                by == null ? null : row.getLastModifiedAt(), by, name);
    }

    /** The migration seeds the row and nothing deletes it; its absence is a broken database, not a 404. */
    private static FreightBudgetSettingJpaEntity single(Optional<FreightBudgetSettingJpaEntity> row) {
        return row.orElseThrow(() -> new IllegalStateException(
                "ordering.freight_budget_setting has no row: V20270204000100 seeds it and nothing deletes it"));
    }
}
