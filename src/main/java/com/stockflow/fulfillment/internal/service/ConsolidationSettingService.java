package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.fulfillment.internal.domain.ConsolidationSetting;
import com.stockflow.fulfillment.internal.entity.ConsolidationSettingChangeJpaEntity;
import com.stockflow.fulfillment.internal.entity.ConsolidationSettingJpaEntity;
import com.stockflow.fulfillment.internal.repository.ConsolidationSettingChangeJpaRepository;
import com.stockflow.fulfillment.internal.repository.ConsolidationSettingJpaRepository;
import com.stockflow.identity.api.IdentityService;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@link ConsolidationSettings} and its change log (VC-13; HOP-DONG-API §3.2 S4-S6). Only the System Admin switches it
 * - the permission says so, not this class. A switch locks the one row first, then compares the version the screen
 * read, then writes the row and one log row, in one transaction: two saves at once queue on the row and the second is
 * refused with {@code OPTIMISTIC_LOCK} instead of both logging a switch from the same "before".
 */
@Service
public class ConsolidationSettingService implements ConsolidationSettings {

    private final ConsolidationSettingJpaRepository settings;
    private final ConsolidationSettingChangeJpaRepository changes;
    private final IdentityService identity;
    private final Clock clock;

    ConsolidationSettingService(ConsolidationSettingJpaRepository settings,
                                ConsolidationSettingChangeJpaRepository changes, IdentityService identity,
                                Clock clock) {
        this.settings = settings;
        this.changes = changes;
        this.identity = identity;
        this.clock = clock;
    }

    /** One logged switch. */
    public record ChangeView(UUID id, Instant changedAt, UUID changedById, String changedByName, boolean allowedBefore,
                             boolean allowedAfter, String note) {
    }

    @Override
    @Transactional(readOnly = true)
    public boolean allowed() {
        return single(settings.findSingle()).isConsolidationAllowed();
    }

    @Override
    @Transactional(readOnly = true)
    public View current() {
        return view(single(settings.findSingle()));
    }

    @Override
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "consolidation-setting")
    public View change(long expectedVersion, boolean consolidationAllowed, String note, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        ConsolidationSettingJpaEntity row = single(settings.lockSingle());
        if (row.getVersion() != expectedVersion) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK);
        }
        Optional<ConsolidationSetting.Change> change = new ConsolidationSetting(row.isConsolidationAllowed())
                .change(consolidationAllowed, note);
        if (change.isEmpty()) {
            return view(row);
        }
        row.apply(change.get().after(), actor);
        // Flushed now so the answer carries the version the next switch must name.
        ConsolidationSettingJpaEntity saved = settings.saveAndFlush(row);
        changes.save(new ConsolidationSettingChangeJpaEntity(Identifiers.newId(), clock.instant(), actor,
                change.get().before(), change.get().after(), change.get().note()));
        return view(saved);
    }

    /** S6: the log, newest first. */
    @Transactional(readOnly = true)
    public Page<ChangeView> changes(int page, int size) {
        Page<ConsolidationSettingChangeJpaEntity> found = changes.findAllByOrderByChangedAtDescIdDesc(
                Pages.of(page, size));
        Set<UUID> people = found.getContent().stream().map(ConsolidationSettingChangeJpaEntity::getChangedBy)
                .collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        return found.map(c -> new ChangeView(c.getId(), c.getChangedAt(), c.getChangedBy(),
                names.get(c.getChangedBy()), c.isAllowedBefore(), c.isAllowedAfter(), c.getNote()));
    }

    private View view(ConsolidationSettingJpaEntity row) {
        UUID by = row.getUpdatedBy();
        String name = by == null ? null : identity.displayNames(Set.of(by)).get(by);
        return new View(row.isConsolidationAllowed(), row.getVersion(), by == null ? null : row.getLastModifiedAt(),
                by, name);
    }

    /** The migration seeds the row and nothing deletes it; its absence is a broken database, not a 404. */
    private static ConsolidationSettingJpaEntity single(Optional<ConsolidationSettingJpaEntity> row) {
        return row.orElseThrow(() -> new IllegalStateException(
                "fulfillment.consolidation_setting has no row: V20270204000110 seeds it and nothing deletes it"));
    }
}
