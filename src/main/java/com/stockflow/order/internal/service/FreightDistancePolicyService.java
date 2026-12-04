package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.domain.FreightDistancePolicy;
import com.stockflow.order.internal.domain.FreightDistancePricing;
import com.stockflow.order.internal.entity.FreightDistanceBandJpaEntity;
import com.stockflow.order.internal.entity.FreightDistancePolicyJpaEntity;
import com.stockflow.order.internal.repository.FreightDistanceBandJpaRepository;
import com.stockflow.order.internal.repository.FreightDistancePolicyJpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The shipping fee policy by distance band x m3 (pricing plan 2026-12-03 section 2; owner decisions Q1, Q3): the Sales
 * Manager saves versions of it, Sales read it and price delivery batches with it ({@link #estimate}).
 *
 * <p><b>Versions are the change log.</b> A save writes a new version - who, when, why and every figure - and never
 * touches an older one (both tables are append-only), so a quote that keeps the version id it priced with keeps its
 * figures, and the log shows from and to by comparing a version with the one before. A save whose figures equal those in
 * force writes nothing.</p>
 *
 * <p><b>Two saves at once.</b> A save locks the version in force first, then reads the highest version number again in a
 * statement of its own: the second of two managers waits on the lock, then sees the first's version and is refused with
 * {@code OPTIMISTIC_LOCK}, as the other settings are.</p>
 *
 * <p><b>Not yet on the quote.</b> The quote module's shipping estimate is being changed on another branch; the quote
 * calls {@link #estimate} and keeps the version id, the distance and the band with the fee (the report of 2026-12-03
 * names the integration point). Nothing here reads or writes a quote.</p>
 */
@Service
public class FreightDistancePolicyService {

    /** A request priced over more batches than a contract ever has is refused, not computed. */
    public static final int MAX_BATCHES = 50;
    private static final BigDecimal CUBIC_CM_PER_M3 = BigDecimal.valueOf(1_000_000);

    private final FreightDistancePolicyJpaRepository policies;
    private final FreightDistanceBandJpaRepository bands;
    private final FreightDistanceService distances;
    private final UomConversionService units;
    private final IdentityService identity;
    private final Clock clock;

    FreightDistancePolicyService(FreightDistancePolicyJpaRepository policies, FreightDistanceBandJpaRepository bands,
                                 FreightDistanceService distances, UomConversionService units,
                                 IdentityService identity, Clock clock) {
        this.policies = policies;
        this.bands = bands;
        this.distances = distances;
        this.units = units;
        this.identity = identity;
        this.clock = clock;
    }

    /**
     * One version as the screen shows it.
     *
     * @param savedByName null for version 1, which the migration wrote
     */
    public record PolicyView(UUID id, int versionNo, FreightDistancePolicy policy, String note, Instant savedAt,
                             UUID savedBy, String savedByName) {
    }

    /**
     * One batch to price: its m3, or its cartons by SKU from which the m3 is worked out (each carton's L x W x H).
     *
     * @param volumeM3 given; null when {@code cartons} is
     * @param cartons  cartons by SKU; null when {@code volumeM3} is
     */
    public record BatchQuery(BigDecimal volumeM3, Map<String, Integer> cartons) {
    }

    /**
     * Where the goods go: the warehouse and the delivery point, from which the road distance is asked; or a band Sales
     * chose by hand.
     *
     * @param bandCode a band chosen by hand; when given, no distance is asked
     */
    public record EstimateQuery(UUID warehouseId, GeoPoint destination, String bandCode, List<BatchQuery> batches) {
    }

    /**
     * The fee, or why there is none yet.
     *
     * @param estimate null when no distance could be had and no band was chosen: Sales choose one ({@code distance}
     *                 says why)
     */
    public record EstimateView(UUID policyId, FreightDistanceService.Distance distance,
                               FreightDistancePricing.Estimate estimate) {
    }

    @Transactional(readOnly = true)
    public PolicyView current() {
        FreightDistancePolicyJpaEntity row = policies.findFirstByOrderByVersionNoDesc().orElseThrow(() ->
                new IllegalStateException("ordering.freight_distance_policy has no version: V20270303000300 seeds one"));
        return view(row, bands.findByPolicyIdOrderByBandNo(row.getId()), names(Set.of(row)));
    }

    /** The versions, newest first: the change log. One query for a page's bands. */
    @Transactional(readOnly = true)
    public Page<PolicyView> versions(int page, int size) {
        Page<FreightDistancePolicyJpaEntity> found = policies.findAllByOrderByVersionNoDesc(Pages.of(page, size));
        Map<UUID, List<FreightDistanceBandJpaEntity>> byPolicy = new HashMap<>();
        if (!found.isEmpty()) {
            for (FreightDistanceBandJpaEntity band : bands.findByPolicyIdInOrderByPolicyIdAscBandNoAsc(
                    found.getContent().stream().map(FreightDistancePolicyJpaEntity::getId).toList())) {
                byPolicy.computeIfAbsent(band.getPolicyId(), id -> new ArrayList<>()).add(band);
            }
        }
        Map<UUID, String> names = names(Set.copyOf(found.getContent()));
        return found.map(row -> view(row, byPolicy.getOrDefault(row.getId(), List.of()), names));
    }

    /**
     * A new version.
     *
     * @param expectedVersionNo the version the screen read
     * @param note              why; required (plan 2.3: who, when and why)
     * @throws BusinessException {@code VALIDATION_FAILED} (bands, amounts, step, a missing or too long note);
     *         {@code OPTIMISTIC_LOCK} when a version was saved since {@code expectedVersionNo}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "freight-distance-policy")
    public PolicyView save(int expectedVersionNo, List<FreightDistancePolicy.BandSpec> specs, BigDecimal minimumFee,
                           BigDecimal roundingStep, String note, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        FreightDistancePolicy wanted = FreightDistancePolicy.of(specs, minimumFee, roundingStep);
        String why = FreightDistancePolicy.reason(note);
        FreightDistancePolicyJpaEntity locked = policies.findTopByOrderByVersionNoDesc().orElseThrow(() ->
                new IllegalStateException("ordering.freight_distance_policy has no version: V20270303000300 seeds one"));
        if (locked.getVersionNo() != expectedVersionNo || policies.latestVersionNo() != expectedVersionNo) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK);
        }
        List<FreightDistanceBandJpaEntity> currentBands = bands.findByPolicyIdOrderByBandNo(locked.getId());
        if (domain(locked, currentBands).sameFiguresAs(wanted)) {
            return view(locked, currentBands, names(Set.of(locked)));
        }
        FreightDistancePolicyJpaEntity saved = policies.save(new FreightDistancePolicyJpaEntity(Identifiers.newId(),
                expectedVersionNo + 1, wanted.minimumFee(), wanted.roundingStep(), why, clock.instant(), actor));
        List<FreightDistanceBandJpaEntity> written = new ArrayList<>();
        for (int i = 0; i < wanted.bands().size(); i++) {
            FreightDistancePolicy.Band band = wanted.bands().get(i);
            written.add(new FreightDistanceBandJpaEntity(Identifiers.newId(), saved.getId(), i + 1, band.code(),
                    band.fromKm(), band.toKm(), band.dropFee(), band.pricePerM3(), band.pricePerExtraKm()));
        }
        bands.saveAll(written);
        policies.flush();
        return view(saved, written, names(Set.of(saved)));
    }

    /**
     * The fee of {@code query}'s batches under the policy in force, as the customer will see it (Q3). The distance is
     * asked of {@link FreightDistanceService} outside any transaction; with none and no band chosen the answer carries
     * no estimate, only why.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} (no batch, too many, a batch with both or neither of m3 and
     *         cartons, a carton with no size, an unknown band); {@code CARTON_SPEC_MISSING}
     */
    public EstimateView estimate(EstimateQuery query) {
        Objects.requireNonNull(query, "query");
        List<BigDecimal> volumes = volumes(query.batches());
        PolicyView policy = current();
        FreightDistanceService.Distance distance;
        FreightDistancePricing.Distance priced;
        if (query.bandCode() != null && !query.bandCode().isBlank()) {
            distance = null;
            // Pricing round 2 item 6: a band by hand only where no road distance can be had.
            if (query.warehouseId() != null && query.destination() != null) {
                FreightDistanceService.Distance road = distances.roadDistance(query.warehouseId(), query.destination());
                if (road.status() == FreightDistanceService.Status.ROAD) {
                    throw bandByHandWithRoad(road.km());
                }
            }
            priced = FreightDistancePricing.Distance.chosenBand(query.bandCode().strip());
        } else {
            if (query.warehouseId() == null) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name the warehouse, or choose a band")
                        .localized("refusal.freight.warehouseOrBand");
            }
            distance = distances.roadDistance(query.warehouseId(), query.destination());
            if (distance.status() != FreightDistanceService.Status.ROAD) {
                return new EstimateView(policy.id(), distance, null);
            }
            priced = FreightDistancePricing.Distance.road(distance.km());
        }
        return new EstimateView(policy.id(), distance, FreightDistancePricing.price(policy.policy(), priced, volumes));
    }

    /**
     * Pricing round 2 item 6: a band chosen by hand would override the road distance the route has - a nearer band, or
     * the open band without its extra-km fee. Refused; the road distance prices it.
     */
    static BusinessException bandByHandWithRoad(BigDecimal km) {
        String shown = km == null ? "?" : km.toPlainString();
        return new BusinessException(ErrorCode.VALIDATION_FAILED, "The route has a road distance of " + shown
                + " km: its band is the distance's, not one chosen by hand",
                List.of(com.stockflow.common.api.FieldError.localized("distanceBandCode", "The route has a road "
                        + "distance", "BandByHandWithRoad", "refusal.freightPolicy.bandByHandWithRoad", shown)))
                .localized("refusal.freightPolicy.bandByHandWithRoad", shown);
    }

    /** Each batch's m3: given, or its cartons' L x W x H (cm) / 1,000,000 summed. */
    private List<BigDecimal> volumes(List<BatchQuery> batches) {
        if (batches == null || batches.isEmpty() || batches.size() > MAX_BATCHES) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Between 1 and " + MAX_BATCHES + " batches");
        }
        List<String> skus = batches.stream().filter(b -> b != null && b.cartons() != null)
                .flatMap(b -> b.cartons().keySet().stream()).map(String::strip).distinct().toList();
        Map<String, UomConversion> cartons = skus.isEmpty() ? Map.of() : cartonUnits(skus);
        List<BigDecimal> volumes = new ArrayList<>();
        for (BatchQuery batch : batches) {
            boolean given = batch != null && batch.volumeM3() != null;
            boolean counted = batch != null && batch.cartons() != null && !batch.cartons().isEmpty();
            if (given == counted) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Each batch has its m3 or its cartons");
            }
            if (given) {
                if (batch.volumeM3().signum() <= 0) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A batch's m3 is above 0");
                }
                volumes.add(batch.volumeM3());
                continue;
            }
            BigDecimal volume = BigDecimal.ZERO;
            for (Map.Entry<String, Integer> line : batch.cartons().entrySet()) {
                if (line.getValue() == null || line.getValue() < 1) {
                    throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A batch carries at least one carton of "
                            + "each SKU it names");
                }
                volume = volume.add(cartonVolume(cartons.get(line.getKey().strip()))
                        .multiply(BigDecimal.valueOf(line.getValue())));
            }
            volumes.add(volume);
        }
        return volumes;
    }

    private static BigDecimal cartonVolume(UomConversion carton) {
        if (carton.lengthCm() == null || carton.widthCm() == null || carton.heightCm() == null
                || carton.lengthCm().signum() <= 0 || carton.widthCm().signum() <= 0
                || carton.heightCm().signum() <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, carton.sku() + " has no carton size to price its "
                    + "volume by").localized("refusal.freightEstimate.cartonSize", carton.sku());
        }
        return carton.lengthCm().multiply(carton.widthCm()).multiply(carton.heightCm())
                .divide(CUBIC_CM_PER_M3);
    }

    private Map<String, UomConversion> cartonUnits(List<String> skus) {
        Map<String, List<UomConversion>> declared = units.conversionsOf(skus.stream().map(Sku::new).toList());
        Map<String, UomConversion> found = new HashMap<>();
        List<String> missing = new ArrayList<>();
        for (String sku : skus) {
            UomConversion.cartonOf(declared.getOrDefault(sku, List.of()))
                    .ifPresentOrElse(carton -> found.put(sku, carton), () -> missing.add(sku));
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.CARTON_SPEC_MISSING, ("%s has no single carton unit (01 BR-03): set "
                    + "its carton specification").formatted(String.join(", ", missing)))
                    .localized("refusal.quote.cartonSpecMissing", String.join(", ", missing));
        }
        return found;
    }

    private static FreightDistancePolicy domain(FreightDistancePolicyJpaEntity row,
                                                List<FreightDistanceBandJpaEntity> rows) {
        return new FreightDistancePolicy(row.getVersionNo(), rows.stream().map(b -> new FreightDistancePolicy.Band(
                b.getCode(), b.getFromKm(), b.getToKm(), b.getDropFee(), b.getPricePerM3(), b.getPricePerExtraKm()))
                .toList(), row.getMinimumFee(), row.getRoundingStep());
    }

    private Map<UUID, String> names(Set<FreightDistancePolicyJpaEntity> rows) {
        Set<UUID> people = rows.stream().map(FreightDistancePolicyJpaEntity::getSavedBy).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        return people.isEmpty() ? Map.of() : identity.displayNames(people);
    }

    private static PolicyView view(FreightDistancePolicyJpaEntity row, List<FreightDistanceBandJpaEntity> rows,
                                   Map<UUID, String> names) {
        return new PolicyView(row.getId(), row.getVersionNo(), domain(row, rows), row.getNote(), row.getSavedAt(),
                row.getSavedBy(), row.getSavedBy() == null ? null : names.get(row.getSavedBy()));
    }
}
