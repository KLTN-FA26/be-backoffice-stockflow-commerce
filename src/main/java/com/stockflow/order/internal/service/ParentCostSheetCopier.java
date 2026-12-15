package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.id.Identifiers;
import com.stockflow.design.spi.PlateSets;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * A revision that only changes ink and reuses its parent's plates gets its parent's cost at once (ADR-0021; KE-HOACH
 * 3.2c T2; BR-Q37; LUONG-NGHIEP-VU "Chỉ đổi màu mực"): when the Production Coordinator approves it with "reuse the
 * older SKU's plates" and the older SKU has a sheet in force, that sheet is copied to the new SKU in the approval's
 * transaction - same breaks, same costs, same last day, origin COPIED_FROM_PARENT, nobody's entry, naming the plate set
 * the two share, and never the older sheet's own band. It prices quotes from the commit, so no pricing request opens
 * for the SKU ({@code CostRequestService} opens none for cartons a sheet in force prices), and the Accountant is told
 * ({@code CostSheetPublished}, origin COPIED_FROM_PARENT) and may replace it.
 *
 * <p>Nothing is copied - the normal pricing request path follows - when the older SKU has no sheet, its sheet is past
 * its last day, the new SKU already has a sheet in force (an Accountant's figure is never overwritten), or the plate
 * set does not hold both SKUs (the copy's one justification, {@code tg_sku_cost_sheet_origin}).</p>
 *
 * <p>Called by {@code PlateSetsAdapter.record} right after the plate choice is written: the approval holds its draft
 * row and the {@code plate-set:<sku>} locks; this takes {@code cost-sheet:<sku>} of both SKUs, sorted - the parent's
 * too, so the sheet it copies cannot be superseded before the approval commits (the deferred origin trigger reads it
 * in force at commit). Nothing on the cost sheet side ever takes a plate set lock, so the two never wait the other way
 * round.</p>
 */
@Component
public class ParentCostSheetCopier {

    private static final Logger log = LoggerFactory.getLogger(ParentCostSheetCopier.class);

    private final CustomerSkus customerSkus;
    private final SkuCostSheetJpaRepository sheets;
    private final PlateUsageQuery plateUsage;
    private final CostSheetService costSheets;
    private final Clock clock;

    ParentCostSheetCopier(CustomerSkus customerSkus, SkuCostSheetJpaRepository sheets, PlateUsageQuery plateUsage,
                          CostSheetService costSheets, Clock clock) {
        this.customerSkus = customerSkus;
        this.sheets = sheets;
        this.plateUsage = plateUsage;
        this.costSheets = costSheets;
        this.clock = clock;
    }

    /**
     * The parent SKU's sheet in force copied to the SKU {@code command} approved with REUSE_PARENT, printing with
     * {@code plateSetId}; any other choice copies nothing.
     *
     * @return the copy, or empty when nothing was copied
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<CostSheet> copyFor(PlateSets.RecordPlates command, UUID plateSetId) {
        if (command.choice() != PlateSets.Choice.REUSE_PARENT || command.parentSnapshotId() == null
                || plateSetId == null) {
            return Optional.empty();
        }
        CustomerSku parent = customerSkus.ofSnapshot(command.parentSnapshotId()).orElse(null);
        CustomerSku revision = customerSkus.findById(command.customerSkuId()).orElse(null);
        if (parent == null || revision == null || parent.id().equals(revision.id())) {
            return Optional.empty();
        }
        Set<UUID> both = plateUsage.skusOf(List.of(plateSetId)).getOrDefault(plateSetId, List.of()).stream()
                .map(PlateUsageQuery.SkuRef::customerSkuId).collect(Collectors.toSet());
        if (!both.contains(parent.id()) || !both.contains(revision.id())) {
            log.warn("Plate set {} does not hold both {} and {}: no cost copied", plateSetId, parent.sku(),
                    revision.sku());
            return Optional.empty();
        }
        new TreeSet<>(List.of(parent.sku(), revision.sku()))
                .forEach(sku -> sheets.lockKey(CostSheetService.LOCK + sku));
        Instant now = clock.instant();
        Optional<CostSheet> source = sheets.findActiveWithBreaks(List.of(parent.sku())).stream()
                .map(CostSheetPersistenceMapper::toDomain).findFirst()
                .filter(sheet -> sheet.isValidOn(BusinessCalendar.date(now)));
        if (source.isEmpty() || !sheets.findActiveWithBreaks(List.of(revision.sku())).isEmpty()) {
            return Optional.empty();
        }
        CostSheet copy = source.get().copiedFor(Identifiers.newId(), revision.id(), revision.sku(),
                revision.ownerCustomerId(), plateSetId, now);
        return Optional.of(costSheets.saveCopy(copy, parent.sku()));
    }
}
