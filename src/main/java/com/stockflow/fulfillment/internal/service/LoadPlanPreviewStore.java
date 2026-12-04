package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.fulfillment.internal.domain.LoadPlanPreviewKind;
import com.stockflow.fulfillment.internal.domain.loadplanning.LoadPlanResult;
import com.stockflow.fulfillment.internal.domain.loadplanning.VehicleSpec;
import com.stockflow.fulfillment.internal.entity.LoadPlanPreviewJpaEntity;
import com.stockflow.fulfillment.internal.repository.LoadPlanPreviewJpaRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Stored load plan previews (XEP-THU; {@code fulfillment.load_plan_preview}): the planner's answer to a calculation the
 * dispatcher has seen and not saved, until the creator accepts it, discards it or its time runs out
 * ({@code stockflow.fulfillment.load-planning.preview-ttl}, 30 minutes by default, owner decision XT-3).
 *
 * <p>The answer is stored as the planner's own {@link LoadPlanResult} record, not as a hand-picked subset of it: what
 * acceptance applies is then exactly what was shown, and no field of the planner's records is rebuilt from a guess. The
 * JSON goes through the application's {@code ObjectMapper}, as the load estimate's does. Callers decide who may read a
 * row; this class only keeps them.</p>
 */
@Component
class LoadPlanPreviewStore {

    /**
     * What acceptance re-applies. {@code specs}: the vehicle types as the planner saw them, by type id (whole-plan kinds;
     * a vehicle preview keeps the vehicle's own spec on the vehicle, so it stores none). {@code given}: the parcels the
     * solver was offered and {@code addPackageIds} the part of them taken from the tray (vehicle kind only; null
     * otherwise).
     */
    record StoredPreview(LoadPlanResult result, Map<UUID, VehicleSpec> specs, List<UUID> given,
                         List<UUID> addPackageIds) { }

    /** The inputs a PLAN_WITH_INPUTS preview applies together with its layout, as the request gave them. */
    record StoredInputs(List<UUID> shipmentIds, List<UUID> vehicleTypeIds, String selectionMode,
                        List<UUID> fillOrderLineIds) { }

    private final LoadPlanPreviewJpaRepository previews;
    private final ObjectMapper json;
    private final Duration ttl;

    LoadPlanPreviewStore(LoadPlanPreviewJpaRepository previews, ObjectMapper json,
                         @Value("${stockflow.fulfillment.load-planning.preview-ttl:PT30M}") Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("stockflow.fulfillment.load-planning.preview-ttl must be positive");
        }
        this.previews = previews;
        this.json = json;
        this.ttl = ttl;
    }

    /** When a preview made at {@code now} stops being acceptable. */
    Instant expiresAt(Instant now) {
        return now.plus(ttl);
    }

    /**
     * Keeps a new preview and deletes the creator's older ones of the same plan: one live preview per plan and
     * creator. Several users may each hold one; the first to accept moves the plan's version and the others go stale.
     */
    LoadPlanPreviewJpaEntity replace(UUID id, UUID loadPlanId, LoadPlanPreviewKind kind, Integer vehicleSeq,
                                     long baseVersion, StoredInputs inputs, StoredPreview stored, UUID createdBy,
                                     Instant now) {
        previews.deleteOf(loadPlanId, createdBy);
        return previews.save(new LoadPlanPreviewJpaEntity(id, loadPlanId, kind, vehicleSeq, baseVersion,
                inputs == null ? null : json.valueToTree(inputs), json.valueToTree(stored), createdBy, now,
                expiresAt(now)));
    }

    Optional<LoadPlanPreviewJpaEntity> find(UUID previewId) {
        return previews.findById(previewId);
    }

    StoredPreview resultOf(LoadPlanPreviewJpaEntity row) {
        return json.convertValue(row.getResult(), StoredPreview.class);
    }

    StoredInputs inputsOf(LoadPlanPreviewJpaEntity row) {
        return row.getInputs() == null ? null : json.convertValue(row.getInputs(), StoredInputs.class);
    }

    /** The preview was accepted: it is gone. */
    void remove(LoadPlanPreviewJpaEntity row) {
        previews.delete(row);
    }

    /** Discard: the creator's own preview of this plan, or nothing (someone else's is not touched, nothing is said). */
    void discard(UUID previewId, UUID loadPlanId, UUID createdBy) {
        previews.deleteOwn(previewId, loadPlanId, createdBy);
    }

    /** The purge: every preview whose time ran out before {@code now}. */
    int purgeExpired(Instant now) {
        return previews.deleteExpired(now);
    }
}
