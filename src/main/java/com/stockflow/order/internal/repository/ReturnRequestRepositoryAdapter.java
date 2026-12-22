package com.stockflow.order.internal.repository;

import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Specs;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.order.internal.domain.CustodyOutcome;
import com.stockflow.order.internal.domain.ReturnClaims;
import com.stockflow.order.internal.domain.ReturnCustodyNoteChoice;
import com.stockflow.order.internal.domain.ReturnDiscrepancy;
import com.stockflow.order.internal.domain.ReturnEvidence;
import com.stockflow.order.internal.domain.ReturnLine;
import com.stockflow.order.internal.domain.ReturnParcel;
import com.stockflow.order.internal.domain.ReturnRequest;
import com.stockflow.order.internal.domain.ReturnRequestRepository;
import com.stockflow.order.internal.domain.ReturnStatus;
import com.stockflow.order.internal.domain.ReturnTransition;
import com.stockflow.order.internal.entity.OrderJpaEntity;
import com.stockflow.order.internal.entity.ReturnRequestDiscrepancyJpaEntity;
import com.stockflow.order.internal.entity.ReturnRequestEvidenceJpaEntity;
import com.stockflow.order.internal.entity.ReturnRequestJpaEntity;
import com.stockflow.order.internal.entity.ReturnRequestLineJpaEntity;
import com.stockflow.order.internal.entity.ReturnRequestReceiptJpaEntity;
import com.stockflow.order.internal.entity.ReturnRequestStatusHistoryJpaEntity;
import jakarta.persistence.EntityManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The only class that speaks both the return's language and its tables. Look up, apply, save - as
 * {@code OrderRepositoryAdapter} does: the managed row is updated in place (never a blind {@code save} of a new
 * instance, which would merge), and the append-only children the aggregate collected since it was loaded are
 * inserted once.
 */
@Repository
class ReturnRequestRepositoryAdapter implements ReturnRequestRepository, ReturnRequestSearch {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final ReturnRequestJpaRepository jpa;
    private final ReturnRequestRecordsJpaRepository records;
    private final ReturnNumberSequence sequence;
    private final EntityManager entityManager;
    private final NamedParameterJdbcTemplate jdbc;

    ReturnRequestRepositoryAdapter(ReturnRequestJpaRepository jpa, ReturnRequestRecordsJpaRepository records,
                                   ReturnNumberSequence sequence, EntityManager entityManager,
                                   NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.jpa = jpa;
        this.records = records;
        this.sequence = sequence;
        this.entityManager = entityManager;
    }

    @Override
    public Optional<ReturnRequest> findById(UUID id) {
        return jpa.findByIdWithLines(id).map(this::toDomain);
    }

    @Override
    public Optional<UUID> orderOf(UUID returnId) {
        return jpa.findOrderIdOf(returnId);
    }

    @Override
    public void touch(UUID returnId, java.time.Instant at) {
        jpa.touch(returnId, at);
    }

    @Override
    public Map<UUID, String> rmaNumbers(java.util.Collection<UUID> returnIds) {
        if (returnIds.isEmpty()) {
            return Map.of();
        }
        return jpa.findRmaNumbers(returnIds).stream()
                .collect(Collectors.toMap(row -> (UUID) row[0], row -> (String) row[1]));
    }

    /**
     * The row lock, then the row as it is now: a copy already in the persistence context is not re-read by the locking
     * query, so the caller would decide on the state from before the wait (the reason {@code OrderRepositoryAdapter}
     * refreshes too).
     */
    @Override
    public Optional<ReturnRequest> findByIdForUpdate(UUID id) {
        return jpa.findByIdForUpdate(id)
                .map(locked -> {
                    entityManager.refresh(locked);
                    return locked;
                })
                .flatMap(locked -> jpa.findByIdWithLines(locked.getId()))
                .map(this::toDomain);
    }

    @Override
    public Optional<ReturnRequest> findByRequestId(UUID requestId) {
        return jpa.findByRequestIdWithLines(requestId).map(this::toDomain);
    }

    @Override
    public List<ReturnRequest> findByOrder(UUID orderId) {
        return jpa.findByOrderIdWithLines(orderId).stream().map(this::toDomain).toList();
    }

    @Override
    public ReturnClaims claimsOf(UUID orderId) {
        // The returns and their lines in the one fetch-joined statement findByOrder starts with; the rest toDomain reads
        // per return (evidence, parcels, history) is not needed to count what is claimed, so it is not read.
        return ReturnClaims.of(jpa.findByOrderIdWithLines(orderId).stream()
                .flatMap(e -> e.getLines().stream()
                        .map(row -> ReturnClaims.Claim.of(e.getShipmentId(), e.getStatus(), toLine(row),
                                e.getOpenDraftReceiptId() != null)))
                .toList());
    }

    @Override
    public List<UUID> awaitingReturnPast(Instant now, int limit) {
        return jpa.awaitingReturnPast(now, PageRequest.of(0, limit));
    }

    @Override
    public String nextRmaNumber(LocalDate day) {
        return "RMA-%s-%04d".formatted(DAY.format(day), sequence.nextFor(day));
    }

    @Override
    public ReturnRequest save(ReturnRequest request) {
        ReturnRequestJpaEntity entity = jpa.findByIdWithLines(request.id()).orElseGet(() -> newEntity(request));
        apply(request, entity);
        jpa.saveAndFlush(entity);
        for (ReturnEvidence photo : request.pullNewEvidence()) {
            ReturnEvidence.Custody custody = photo.custody();
            records.insert(new ReturnRequestEvidenceJpaEntity(photo.id(), request.id(), photo.stage().name(),
                    photo.fileKey(), photo.originalName(), photo.contentType(), photo.sizeBytes(), photo.uploadedBy(),
                    photo.uploadedAt()).withCustody(custody == null ? null : custody.sku(),
                    custody == null ? null : custody.lpn(), custody == null ? null : custody.quantity(),
                    custody == null ? null : custody.note()));
        }
        for (ReturnParcel parcel : request.pullNewParcels()) {
            records.insert(new ReturnRequestReceiptJpaEntity(parcel.goodsReceiptId(), request.id(), parcel.parcel(),
                    parcel.receiptNumber(), parcel.locationCode(), parcel.receivedBy(), parcel.receivedAt()));
        }
        for (ReturnDiscrepancy found : request.pullNewDiscrepancies()) {
            records.insert(new ReturnRequestDiscrepancyJpaEntity(found.id(), request.id(), found.lineId(),
                    found.kind().name(), found.sku(), found.quantity(), found.note(), found.recordedBy(),
                    found.recordedAt()));
        }
        // Audit round 3 RAD-3: how a custody note's goods end. The note is append-only; its outcome is written once
        // when chosen, replaced while the goods are still kept, and ended once - tg_return_custody_outcome refuses
        // any change after that.
        List<CustodyOutcome> outcomes = request.pullChangedCustodyOutcomes();
        if (!outcomes.isEmpty()) {
            // JDBC on the transaction's connection, after the entities are flushed: a native JPA query binds a null
            // moment untyped, which PostgreSQL refuses for a timestamptz column.
            entityManager.flush();
            for (CustodyOutcome outcome : outcomes) {
                jdbc.update("""
                        INSERT INTO ordering.return_custody_outcome (evidence_id, return_request_id, choice,
                            choice_note, taken_by_return_id, chosen_by, chosen_at, ended_at, ended_by, ended_note)
                        VALUES (:evidence, :request, :choice, :choiceNote, :takenBy, :chosenBy, :chosenAt, :endedAt,
                                :endedBy, :endedNote)
                        ON CONFLICT (evidence_id) DO UPDATE SET choice = EXCLUDED.choice,
                            choice_note = EXCLUDED.choice_note, taken_by_return_id = EXCLUDED.taken_by_return_id,
                            chosen_by = EXCLUDED.chosen_by, chosen_at = EXCLUDED.chosen_at,
                            ended_at = EXCLUDED.ended_at, ended_by = EXCLUDED.ended_by,
                            ended_note = EXCLUDED.ended_note, last_modified_at = NOW(),
                            version = ordering.return_custody_outcome.version + 1""",
                        new MapSqlParameterSource().addValue("evidence", outcome.evidenceId())
                                .addValue("request", request.id())
                                .addValue("choice", outcome.choice().name())
                                .addValue("choiceNote", outcome.choiceNote(), Types.VARCHAR)
                                .addValue("takenBy", outcome.takenByReturnId(), Types.OTHER)
                                .addValue("chosenBy", outcome.chosenBy())
                                .addValue("chosenAt", at(outcome.chosenAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                                .addValue("endedAt", at(outcome.endedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                                .addValue("endedBy", outcome.endedBy(), Types.OTHER)
                                .addValue("endedNote", outcome.endedNote(), Types.VARCHAR));
            }
        }
        // History is written here, where every save passes, so no transition can forget it (as for orders).
        for (ReturnTransition step : request.pullTransitions()) {
            records.insert(new ReturnRequestStatusHistoryJpaEntity(Identifiers.newId(), request.id(),
                    step.from() == null ? null : step.from().name(), step.to().name(), step.reason(), step.actor(),
                    step.at()));
        }
        entityManager.flush();
        return findById(request.id()).orElseThrow();
    }

    /** A moment as the native queries bind it: typed even when null, which a bare null is not. */
    private static java.time.OffsetDateTime at(Instant moment) {
        return moment == null ? null : java.time.OffsetDateTime.ofInstant(moment, java.time.ZoneOffset.UTC);
    }

    /** The custody notes' outcomes of the return, with the RMA number of a supplementary return that takes the goods. */
    private List<CustodyOutcome> custodyOutcomesOf(UUID returnRequestId) {
        return jdbc.query("""
                SELECT o.evidence_id, o.choice, o.choice_note, o.taken_by_return_id, t.rma_number, o.chosen_by,
                       o.chosen_at, o.ended_at, o.ended_by, o.ended_note
                  FROM ordering.return_custody_outcome o
                  LEFT JOIN ordering.return_request t ON t.id = o.taken_by_return_id
                 WHERE o.return_request_id = :request""", new MapSqlParameterSource("request", returnRequestId),
                (rs, n) -> new CustodyOutcome(rs.getObject("evidence_id", UUID.class),
                        ReturnCustodyNoteChoice.valueOf(rs.getString("choice")), rs.getString("choice_note"),
                        rs.getObject("taken_by_return_id", UUID.class), rs.getString("rma_number"),
                        rs.getObject("chosen_by", UUID.class), instant(rs.getTimestamp("chosen_at")),
                        instant(rs.getTimestamp("ended_at")), rs.getObject("ended_by", UUID.class),
                        rs.getString("ended_note")));
    }

    private static Instant instant(java.sql.Timestamp moment) {
        return moment == null ? null : moment.toInstant();
    }

    @Override
    public List<ReturnTransition> history(UUID returnRequestId) {
        return records.historyOf(returnRequestId).stream()
                .map(row -> new ReturnTransition(statusOrNull(row.getFromStatus()), statusOrNull(row.getToStatus()),
                        row.getActorId(), row.getReason(), row.getOccurredAt()))
                .toList();
    }

    @Override
    public Page<ReturnRequestRow> search(Criteria criteria, Pageable pageable) {
        Specification<ReturnRequestJpaEntity> spec = Specification.allOf(
                Specs.eq("customerId", criteria.customerId()),
                // Specs.in: null is any customer (never empty: Criteria refuses it).
                Specs.in("customerId", criteria.customerIds()),
                Specs.eq("orderId", criteria.orderId()),
                criteria.statuses() == null || criteria.statuses().isEmpty() ? Specs.all()
                        : Specs.in("status", criteria.statuses()),
                Specs.eq("vatAdjustmentRequired", criteria.vatAdjustment()),
                criteria.text() == null || criteria.text().isBlank() ? Specs.all()
                        : Specs.<ReturnRequestJpaEntity>contains("rmaNumber", criteria.text())
                        .or(Specs.contains("orderNumber", criteria.text())),
                inScopeWarehouses());
        // The lines are LAZY and not touched: a page is one query (plus its count).
        return jpa.findAll(spec, pageable).map(ReturnRequestRepositoryAdapter::toRow);
    }

    /**
     * BR-SEC-002 (review of #195, N10): staff limited to warehouses list the returns of orders their warehouses ship.
     * The return has no warehouse of its own; its order's is the one that shipped and takes the goods back. A
     * subquery on the same schema, no join of another module's table.
     */
    private static Specification<ReturnRequestJpaEntity> inScopeWarehouses() {
        return WarehouseScope.restriction()
                .<Specification<ReturnRequestJpaEntity>>map(allowed -> (root, query, cb) -> {
                    if (allowed.ids().isEmpty()) {
                        return cb.disjunction();
                    }
                    var shipped = query.subquery(UUID.class);
                    var order = shipped.from(OrderJpaEntity.class);
                    shipped.select(order.get("id")).where(order.get("warehouseId").in(allowed.ids()));
                    return root.get("orderId").in(shipped);
                }).orElse(Specs.all());
    }

    // ---- mapping ---------------------------------------------------------------------------------------------------

    private static ReturnRequestJpaEntity newEntity(ReturnRequest r) {
        ReturnRequestJpaEntity entity = new ReturnRequestJpaEntity(r.id(), r.rmaNumber(), r.orderId(), r.orderNumber(),
                r.customerId(), r.requestId(), r.channel(), r.reason(), r.description(), r.requestedResolution(),
                r.requestedBy(), r.requestedAt(), r.currency(), r.windowOverride());
        entity.againstShipment(r.shipmentId());
        for (ReturnLine line : r.lines()) {
            entity.addLine(new ReturnRequestLineJpaEntity(line.id(), line.orderLineId(), line.sku(),
                    line.customPrinted(), line.unitPrice(), line.requestedQuantity()));
        }
        return entity;
    }

    private static void apply(ReturnRequest r, ReturnRequestJpaEntity entity) {
        entity.applyStatus(r.status());
        entity.applyReview(r.decidedBy(), r.decidedAt(), r.decisionNote(), r.rejectionReason(), r.returnRequired(),
                r.returnDeadline());
        entity.applyReceipt(r.receivedBy(), r.receivedAt(), r.receivingLocation(), r.goodsReceiptId());
        entity.applyResolution(r.moneyMode(), r.settlementAmount(), r.proposedBy(), r.proposedAt(), r.resolutionNote(),
                r.settledBy(), r.settledAt(), r.money().refunded(), r.money().offset(), r.vatAdjustmentRequired());
        entity.applyEnd(r.cancelledBy(), r.cancellationReason(), r.closedAt());
        entity.applyRefusal(r.refusalReason(), r.refusalNote(), r.openDraftReceiptId());
        entity.applyCustodyChoice(r.custodyChoice(), r.custodyChoiceNote(), r.custodyChoiceBy(), r.custodyChoiceAt());
        Map<UUID, ReturnRequestLineJpaEntity> rows = entity.getLines().stream()
                .collect(Collectors.toMap(ReturnRequestLineJpaEntity::getId, Function.identity()));
        for (ReturnLine line : r.lines()) {
            rows.get(line.id()).apply(line.approvedQuantity(), line.receivedQuantity(), line.refundQuantity(),
                    line.refundAmount());
        }
    }

    private static ReturnLine toLine(ReturnRequestLineJpaEntity row) {
        return new ReturnLine(row.getId(), row.getOrderLineId(), row.getSku(), row.isCustomPrinted(),
                row.getUnitPrice(), row.getQuantity()).restore(row.getApprovedQuantity(),
                row.getReceivedQuantity(), row.getRefundQuantity(), row.getRefundAmount());
    }

    private ReturnRequest toDomain(ReturnRequestJpaEntity e) {
        List<ReturnLine> lines = e.getLines().stream().map(ReturnRequestRepositoryAdapter::toLine).toList();
        ReturnRequest request = new ReturnRequest(e.getId(), e.getRmaNumber(), e.getOrderId(), e.getOrderNumber(),
                e.getCustomerId(), e.getRequestId(), e.getChannel(), e.getReasonCode(), e.getNote(),
                e.getRequestedResolution(), e.getRequestedBy(), e.getRequestedAt(), e.getCurrency(), lines,
                e.getWindowOverrideReason(), e.getStatus(), e.getVersion());
        request.restoreShipment(e.getShipmentId());
        request.restoreProgress(e.getDecidedBy(), e.getDecidedAt(), e.getDecisionNote(), e.getRejectionReason(),
                e.getReturnRequired(), e.getReturnDeadline(), e.getReceivedBy(), e.getReceivedAt(),
                e.getReceivingLocationCode(), e.getGoodsReceiptId());
        request.restoreResolution(e.getMoneyMode(), e.getSettlementAmount(), e.getProposedBy(), e.getProposedAt(),
                e.getResolutionNote(), e.getSettledBy(), e.getSettledAt(),
                new ReturnRequest.MoneyOutcome(e.getOffsetAmount(), e.getRefundedAmount()),
                e.isVatAdjustmentRequired(), e.getCancelledBy(), e.getCancellationReason(), e.getClosedAt());
        request.restoreRefusal(e.getRefusalReason(), e.getRefusalNote(), e.getOpenDraftReceiptId());
        request.restoreCustodyChoice(e.getCustodyChoice(), e.getCustodyChoiceNote(), e.getCustodyChoiceBy(),
                e.getCustodyChoiceAt());
        request.restoreRecords(
                records.evidenceOf(e.getId()).stream().map(row -> new ReturnEvidence(row.getId(),
                        ReturnEvidence.Stage.valueOf(row.getStage()), row.getFileKey(), row.getOriginalName(),
                        row.getContentType(), row.getSizeBytes(), row.getUploadedBy(), row.getUploadedAt(),
                        row.getCustodyQuantity() == null ? null : new ReturnEvidence.Custody(row.getCustodySku(),
                                row.getCustodyLpn(), row.getCustodyQuantity(), row.getCustodyNote()))).toList(),
                records.discrepanciesOf(e.getId()).stream().map(row -> new ReturnDiscrepancy(row.getId(),
                        row.getReturnRequestLineId(), ReturnDiscrepancy.Kind.valueOf(row.getKind()), row.getSku(),
                        row.getQuantity(), row.getNote(), row.getRecordedBy(), row.getRecordedAt())).toList());
        request.restoreCustodyOutcomes(custodyOutcomesOf(e.getId()));
        request.restoreParcels(records.parcelsOf(e.getId()).stream().map(row -> new ReturnParcel(
                row.getGoodsReceiptId(), row.getParcel(), row.getReceiptNumber(), row.getReceivingLocationCode(),
                row.getReceivedBy(), row.getReceivedAt())).toList());
        return request;
    }

    private static ReturnRequestRow toRow(ReturnRequestJpaEntity e) {
        return new ReturnRequestRow(e.getId(), e.getRmaNumber(), e.getOrderId(), e.getOrderNumber(), e.getCustomerId(),
                e.getStatus(), e.getReasonCode(), e.getRequestedResolution(), e.getChannel().name(), e.getRequestedAt(),
                e.getReturnDeadline(), e.getSettlementAmount(), e.getRefundedAmount(), e.getOffsetAmount(),
                e.getCurrency(), e.isVatAdjustmentRequired(), e.getClosedAt(), e.getVersion(), e.getShipmentId(),
                e.getRefusalReason(), e.getStatus() != null && com.stockflow.order.internal.domain.ReturnRequest
                        .receiptOpenable(e.getStatus(), e.getReturnRequired(), e.getDecidedAt()),
                e.getOpenDraftReceiptId() != null, e.getDecidedAt());
    }

    private static ReturnStatus statusOrNull(String name) {
        if (name == null) {
            return null;
        }
        try {
            return ReturnStatus.valueOf(name);
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }
}
