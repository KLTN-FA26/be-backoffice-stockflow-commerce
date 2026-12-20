package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.entity.SkuCostSheetChangeJpaEntity;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.PricingRequestQueries;
import com.stockflow.order.internal.repository.SkuCostSheetChangeJpaRepository;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * D13 (owner 18/12): a request asking exactly what an earlier request of the same customer asked - the same lines,
 * cartons, batches and split, the same delivery address ({@link PricingRequest#fingerprint}); the delivery dates are not
 * compared, and no producer or warehouse is part of it (owner 20/12) - takes that request's costs while they are in force, so the Accountant is not
 * asked twice for the same figures. Each line's sheet is copied as REUSED, nobody's entry, from today to the earlier
 * sheet's last day; the request is COSTED naming the earlier one.
 *
 * <p>Called at the end of the coordinator's feasibility confirmation, in its transaction, after the request with its
 * fingerprint was written. The earlier request's sheets are read, not locked: a sheet in force is only ever
 * superseded under its own request's lock, and {@code tg_sku_cost_sheet_origin} checks the copy against its source at
 * commit.</p>
 */
@Component
class PricingCostReuse {

    private final PricingRequestRepository requests;
    private final PricingRequestQueries queries;
    private final SkuCostSheetJpaRepository sheets;
    private final SkuCostSheetChangeJpaRepository sheetChanges;

    PricingCostReuse(PricingRequestRepository requests, PricingRequestQueries queries, SkuCostSheetJpaRepository sheets,
                     SkuCostSheetChangeJpaRepository sheetChanges) {
        this.requests = requests;
        this.queries = queries;
        this.sheets = sheets;
        this.sheetChanges = sheetChanges;
    }

    /**
     * Reuses the costs of the newest qualifying earlier request, if any: {@code request} (read under its lock,
     * AWAITING_COST) becomes COSTED and is saved, its sheets written. Empty when nothing qualifies.
     *
     * @return the earlier request whose costs were taken
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<PricingRequest> reuse(PricingRequest request, Instant at) {
        if (request.fingerprint() == null) {
            return Optional.empty();
        }
        LocalDate today = BusinessCalendar.date(at);
        for (UUID candidate : queries.reuseCandidates(request.customerId(), request.fingerprint(), request.id())) {
            PricingRequest earlier = requests.findById(candidate).orElse(null);
            if (earlier == null) {
                continue;
            }
            List<CostSheet> inForce = sheets.findActiveOfRequest(earlier.id()).stream()
                    .map(CostSheetPersistenceMapper::toDomain).toList();
            if (!request.canReuse(earlier, inForce, today)) {
                continue;
            }
            List<CostSheet> copies = request.reuseCosts(earlier, inForce, Identifiers::newId, at);
            requests.save(request);
            for (CostSheet copy : copies) {
                sheets.saveAndFlush(CostSheetPersistenceMapper.toNewRow(copy));
                sheetChanges.save(new SkuCostSheetChangeJpaEntity(Identifiers.newId(), copy.id(), copy.sku(),
                        CostSheet.Origin.REUSED.name(), null, at, null));
            }
            return Optional.of(earlier);
        }
        return Optional.empty();
    }
}
