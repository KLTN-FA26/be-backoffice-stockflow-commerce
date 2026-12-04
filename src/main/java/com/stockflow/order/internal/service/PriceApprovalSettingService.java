package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.PriceApprovalSetting;
import com.stockflow.order.internal.domain.PriceApprovalThreshold;
import com.stockflow.order.internal.entity.PriceApprovalSettingChangeJpaEntity;
import com.stockflow.order.internal.entity.PriceApprovalSettingJpaEntity;
import com.stockflow.order.internal.repository.PriceApprovalSettingChangeJpaRepository;
import com.stockflow.order.internal.repository.PriceApprovalSettingJpaRepository;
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
 * The price-approval threshold on screen (kltn-docs 14 BR-10, D40; pricing plan 2026-12-03 section 1, owner decision
 * Q6): the Sales Manager changes it, Sales read it, and every change that moves it is logged - who, when, from, to, why.
 * It replaces {@code stockflow.order.quote.price-approval-percent}: the quote's price check reads it through
 * {@link PriceApprovalThreshold}, so a change applies to the next check and moves no review already decided (each keeps
 * the threshold it was decided at).
 *
 * <p>An update locks the one row first, compares the version the screen read, then writes the row and one log row in one
 * transaction, as {@link FreightBudgetSettingService}: of two managers saving at once the second is refused with
 * {@code OPTIMISTIC_LOCK} instead of both logging from the same "before". A save that changes nothing writes nothing.</p>
 */
@Service
public class PriceApprovalSettingService implements PriceApprovalThreshold {

    private final PriceApprovalSettingJpaRepository settings;
    private final PriceApprovalSettingChangeJpaRepository changes;
    private final IdentityService identity;
    private final Clock clock;

    PriceApprovalSettingService(PriceApprovalSettingJpaRepository settings,
                                PriceApprovalSettingChangeJpaRepository changes, IdentityService identity,
                                Clock clock) {
        this.settings = settings;
        this.changes = changes;
        this.identity = identity;
        this.clock = clock;
    }

    /**
     * The threshold in force and who changed it last.
     *
     * @param updatedAt     null while it is the seeded value
     * @param updatedByName null while it is the seeded value
     */
    public record View(BigDecimal thresholdPercent, long version, Instant updatedAt, UUID updatedBy,
                       String updatedByName) {
    }

    /** One logged change. */
    public record ChangeView(UUID id, Instant changedAt, UUID changedById, String changedByName,
                             BigDecimal thresholdBefore, BigDecimal thresholdAfter, String note) {
    }

    @Override
    @Transactional(readOnly = true)
    public BigDecimal percent() {
        return single(settings.findSingle()).getThresholdPercent();
    }

    /** The threshold as a value, with its floor arithmetic. */
    @Transactional(readOnly = true)
    public PriceApprovalSetting current() {
        return new PriceApprovalSetting(percent());
    }

    @Transactional(readOnly = true)
    public View view() {
        return view(single(settings.findSingle()));
    }

    /**
     * A new threshold, logged when it moves.
     *
     * @param expectedVersion the version the screen read
     * @param note            why, optional (blank counts as none)
     * @throws BusinessException {@code VALIDATION_FAILED} (outside [0, 100), more than 2 decimals, a note above 500
     *         characters); {@code OPTIMISTIC_LOCK} when someone saved since {@code expectedVersion}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "price-approval-setting")
    public View update(long expectedVersion, BigDecimal thresholdPercent, String note, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        PriceApprovalSettingJpaEntity row = single(settings.lockSingle());
        if (row.getVersion() != expectedVersion) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK);
        }
        PriceApprovalSetting current = new PriceApprovalSetting(row.getThresholdPercent());
        Optional<PriceApprovalSetting.Change> change = current.change(thresholdPercent, note);
        if (change.isEmpty()) {
            return view(row);
        }
        BigDecimal after = change.get().after().thresholdPercent();
        row.apply(after, actor);
        // Flushed now so the answer carries the version the next save must name.
        PriceApprovalSettingJpaEntity saved = settings.saveAndFlush(row);
        changes.save(new PriceApprovalSettingChangeJpaEntity(Identifiers.newId(), clock.instant(), actor,
                current.thresholdPercent(), after, change.get().note()));
        return view(saved);
    }

    /** The log, newest first. */
    @Transactional(readOnly = true)
    public Page<ChangeView> changes(int page, int size) {
        Page<PriceApprovalSettingChangeJpaEntity> found = changes.findAllByOrderByChangedAtDescIdDesc(
                Pages.of(page, size));
        Set<UUID> people = found.getContent().stream().map(PriceApprovalSettingChangeJpaEntity::getChangedBy)
                .collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        return found.map(c -> new ChangeView(c.getId(), c.getChangedAt(), c.getChangedBy(),
                names.get(c.getChangedBy()), c.getThresholdBefore(), c.getThresholdAfter(), c.getNote()));
    }

    private View view(PriceApprovalSettingJpaEntity row) {
        UUID by = row.getUpdatedBy();
        String name = by == null ? null : identity.displayNames(Set.of(by)).get(by);
        return new View(row.getThresholdPercent(), row.getVersion(), by == null ? null : row.getLastModifiedAt(), by,
                name);
    }

    /** The migration seeds the row and nothing deletes it; its absence is a broken database, not a 404. */
    private static PriceApprovalSettingJpaEntity single(Optional<PriceApprovalSettingJpaEntity> row) {
        return row.orElseThrow(() -> new IllegalStateException(
                "ordering.price_approval_setting has no row: V20270303000100 seeds it and nothing deletes it"));
    }
}
