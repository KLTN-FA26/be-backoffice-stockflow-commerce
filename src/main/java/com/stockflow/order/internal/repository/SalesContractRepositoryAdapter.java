package com.stockflow.order.internal.repository;

import com.stockflow.common.domain.Money;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.IdLists;
import com.stockflow.order.internal.domain.ContractAgreement;
import com.stockflow.order.internal.domain.ContractParty;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.PaymentMilestone;
import com.stockflow.order.internal.domain.PlannedInstallment;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.SalesContractStatus;
import com.stockflow.order.internal.entity.SalesContractJpaEntity;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * {@link SalesContractRepository}: the contract row through JPA, its delivery schedule and payment plan in SQL. A
 * draft's schedule and plan are written whole on every save - deleted and inserted again, after the contract row is
 * flushed so their foreign keys find it. Once the contract is sent they are never written again; the database refuses it
 * too ({@code tg_delivery_batch_draft} and its siblings).
 */
@Repository
class SalesContractRepositoryAdapter implements SalesContractRepository {

    private final SalesContractJpaRepository jpa;
    private final NamedParameterJdbcTemplate named;
    private final EntityManager entityManager;

    SalesContractRepositoryAdapter(SalesContractJpaRepository jpa, JdbcTemplate jdbc, EntityManager entityManager) {
        this.jpa = jpa;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.entityManager = entityManager;
    }

    @Override
    public Optional<SalesContract> findLiveByOrderId(UUID orderId) {
        return jpa.findLiveByOrderId(orderId).map(entity -> restore(List.of(entity)).getFirst());
    }

    @Override
    public Map<UUID, SalesContract> findLiveByOrderIds(Collection<UUID> orderIds) {
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        // Chunked: JPQL, and the restore's IN (:ids), bind one parameter per id; the driver takes 65,535 (review N-4).
        Map<UUID, SalesContract> byOrder = new HashMap<>();
        for (List<UUID> chunk : IdLists.chunks(new java.util.LinkedHashSet<>(orderIds))) {
            restore(jpa.findLiveByOrderIds(chunk)).forEach(c -> byOrder.put(c.orderId(), c));
        }
        return byOrder;
    }

    @Override
    public List<SalesContract> findByOrderId(UUID orderId) {
        return restore(jpa.findByOrderIdOrderByCreatedAtDesc(orderId));
    }

    @Override
    public int countByOrderId(UUID orderId) {
        return jpa.countByOrderId(orderId);
    }

    @Override
    public SalesContract save(SalesContract contract) {
        SalesContractJpaEntity entity = jpa.findById(contract.id()).orElse(null);
        boolean created = entity == null;
        if (created) {
            ContractParty seller = contract.seller();
            ContractParty buyer = contract.buyer();
            entity = new SalesContractJpaEntity(contract.id(), contract.contractNumber(), contract.orderId(),
                    seller.name(), seller.taxCode(), seller.address(), seller.representative(),
                    seller.representativeTitle(), buyer.name(), buyer.taxCode(), buyer.address(),
                    buyer.representative(), buyer.representativeTitle(), contract.salesOwnerId());
            entity.drawnUpBy(contract.drawnUpBy());
        } else if (entity.getVersion() != contract.version()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Contract %s changed since it was read"
                    .formatted(contract.contractNumber()));
        }
        entity.apply(contract.status(), contract.freeSampleRounds(), contract.sentAt(), contract.sentBy(),
                contract.sentDocumentKey(), contract.signedOn(), contract.signedFileKey(), contract.signedFileName(),
                contract.signedAt(), contract.signedBy(), contract.cancelledAt(), contract.cancelledBy(),
                contract.cancellationReason(), contract.completedAt());
        boolean wasWaiting = !created && entity.isCreditReviewPending();
        entity.applyLiquidated(contract.liquidatedAt());
        entity.applyAgreement(contract.agreement(), contract.nonStandard());
        entity.applySigning(contract.revision(), contract.signBy(), contract.customerSignedAt());
        entity.applyTermsReview(contract.termsReview(), contract.termsReviewNote(), contract.termsReviewRequestedBy(),
                contract.termsReviewRequestedAt(), contract.termsReviewedBy(), contract.termsReviewedAt());
        entity.agreeReturnWindow(contract.returnWindowDays());
        entity.printFailedDeliveryReplyDays(contract.failedDeliveryReplyDays());
        entity.creditReview(contract.creditReviewPending());
        entity.contentStaleSince(contract.contentStaleSince());
        SalesContractJpaEntity saved = jpa.saveAndFlush(entity);
        if (wasWaiting && contract.status() == SalesContractStatus.CANCELLED) {
            // 15 BR-11: cancelled while it waited for accounting - by Sales, or with its order - its review is withdrawn
            // with the cancellation's reason, on every path that cancels it.
            named.update("""
                    UPDATE ordering.contract_credit_review
                       SET outcome = 'WITHDRAWN', decided_by = :by, decided_at = :at, note = :note,
                           version = version + 1, last_modified_at = :at
                     WHERE contract_id = :contract AND outcome = 'PENDING'""", new MapSqlParameterSource()
                    .addValue("by", contract.cancelledBy())
                    .addValue("at", java.sql.Timestamp.from(contract.cancelledAt()))
                    .addValue("note", contract.cancellationReason())
                    .addValue("contract", contract.id()));
        }
        if (contract.status() == SalesContractStatus.DRAFT) {
            writeTerms(contract);
            if (!created) {
                // A draft whose schedule or plan alone changed leaves its row as it was, and Hibernate would write no
                // new version: the next editor holding the old one would then overwrite this one unseen.
                named.update("UPDATE ordering.sales_contract SET version = version + 1 WHERE id = :id",
                        new MapSqlParameterSource("id", contract.id()));
                entityManager.refresh(saved);
            }
        }
        return restore(saved, contract.schedule(), contract.plan());
    }

    @Override
    public Set<String> referencedKeys(Collection<String> keys) {
        if (keys.isEmpty()) {
            return Set.of();
        }
        Set<String> kept = new HashSet<>(jpa.sentDocumentKeysIn(keys));
        kept.addAll(jpa.signedFileKeysIn(keys));
        // Every column that names a stored file, kept while a row names it: the PDF handed to the company's signer to
        // sign outside and its certificate page, the files of the evidence (a customer's uploaded signed file, the
        // company's signed file, the certificate page), and the PDF of every revision sent.
        MapSqlParameterSource in = new MapSqlParameterSource("keys", keys);
        kept.addAll(named.queryForList("SELECT outside_document_key FROM ordering.sales_contract "
                + "WHERE outside_document_key IN (:keys)", in, String.class));
        kept.addAll(named.queryForList("SELECT outside_page_key FROM ordering.sales_contract "
                + "WHERE outside_page_key IN (:keys)", in, String.class));
        kept.addAll(named.queryForList("SELECT file_key FROM ordering.sales_contract_signature "
                + "WHERE file_key IN (:keys)", in, String.class));
        kept.addAll(named.queryForList("SELECT certificate_page_key FROM ordering.sales_contract_signature "
                + "WHERE certificate_page_key IN (:keys)", in, String.class));
        // The stamped copy of a signed contract made to be read: not evidence, but named by its row as long as it lives.
        kept.addAll(named.queryForList("SELECT file_key FROM ordering.sales_contract_signed_copy "
                + "WHERE file_key IN (:keys)", in, String.class));
        // What each earlier revision was sent as: the contract row names only its current revision's PDF, and an
        // earlier one stays the record of what the customer was sent before asking for changes.
        kept.addAll(named.queryForList("SELECT sent_document_key FROM ordering.sales_contract_revision "
                + "WHERE sent_document_key IN (:keys)", in, String.class));
        // The customer's consent on file to a change the signed contract did not foresee (BE-2 review S2-5): a moved
        // delivery window (17 BR-28) and a delivery address changed after signing (HOP-DONG-API-2 AC). Each is kept
        // under the contract's retention - the record of what the customer agreed to - so the sweep must not call it
        // orphaned.
        kept.addAll(named.queryForList("SELECT evidence_file_key FROM ordering.delivery_batch_window_change "
                + "WHERE evidence_file_key IN (:keys)", in, String.class));
        kept.addAll(named.queryForList("SELECT evidence_file_key FROM ordering.order_address_change "
                + "WHERE evidence_file_key IN (:keys)", in, String.class));
        return kept;
    }

    private void writeTerms(SalesContract contract) {
        MapSqlParameterSource of = new MapSqlParameterSource("contract", contract.id());
        named.update("DELETE FROM ordering.contract_payment_installment WHERE contract_id = :contract", of);
        named.update("DELETE FROM ordering.delivery_batch WHERE contract_id = :contract", of);
        Map<Integer, UUID> batchIds = new HashMap<>();
        List<MapSqlParameterSource> batches = new ArrayList<>();
        List<MapSqlParameterSource> lines = new ArrayList<>();
        for (DeliveryBatch batch : contract.schedule()) {
            batchIds.put(batch.seq(), batch.id());
            batches.add(new MapSqlParameterSource()
                    .addValue("id", batch.id())
                    .addValue("contract", contract.id())
                    .addValue("seq", batch.seq())
                    .addValue("start", batch.windowStart() == null ? null : Date.valueOf(batch.windowStart()))
                    .addValue("end", batch.windowEnd() == null ? null : Date.valueOf(batch.windowEnd())));
            for (DeliveryBatch.Line line : batch.lines()) {
                lines.add(new MapSqlParameterSource()
                        .addValue("id", line.id())
                        .addValue("batch", batch.id())
                        .addValue("line", line.orderLineId())
                        .addValue("cartons", line.cartons()));
            }
        }
        named.batchUpdate("""
                INSERT INTO ordering.delivery_batch (id, contract_id, seq, window_start, window_end)
                VALUES (:id, :contract, :seq, :start, :end)""", batches.toArray(MapSqlParameterSource[]::new));
        named.batchUpdate("""
                INSERT INTO ordering.delivery_batch_line (id, delivery_batch_id, order_line_id, cartons)
                VALUES (:id, :batch, :line, :cartons)""", lines.toArray(MapSqlParameterSource[]::new));
        List<MapSqlParameterSource> installments = new ArrayList<>();
        for (PlannedInstallment installment : contract.plan()) {
            installments.add(new MapSqlParameterSource()
                    .addValue("id", installment.id())
                    .addValue("contract", contract.id())
                    .addValue("seq", installment.seq())
                    .addValue("name", installment.name())
                    .addValue("milestone", installment.milestone().name())
                    .addValue("percent", installment.percent())
                    .addValue("amount", installment.amount().amount())
                    .addValue("due", installment.dueDays())
                    .addValue("batch", installment.deliveryBatchSeq() == null ? null
                            : batchIds.get(installment.deliveryBatchSeq())));
        }
        named.batchUpdate("""
                INSERT INTO ordering.contract_payment_installment (id, contract_id, seq, name, milestone, percent,
                    amount, due_days, delivery_batch_id)
                VALUES (:id, :contract, :seq, :name, :milestone, :percent, :amount, :due, :batch)""",
                installments.toArray(MapSqlParameterSource[]::new));
    }

    /** The contracts with their schedules and plans: three queries, whatever the number of contracts. */
    private List<SalesContract> restore(List<SalesContractJpaEntity> entities) {
        if (entities.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = entities.stream().map(SalesContractJpaEntity::getId).toList();
        MapSqlParameterSource of = new MapSqlParameterSource("ids", ids);
        Map<UUID, List<DeliveryBatch.Line>> linesByBatch = new HashMap<>();
        named.query("""
                SELECT l.id, l.delivery_batch_id, l.order_line_id, l.cartons
                  FROM ordering.delivery_batch_line l
                  JOIN ordering.delivery_batch b ON b.id = l.delivery_batch_id
                 WHERE b.contract_id IN (:ids)
                 ORDER BY l.id""", of, row -> {
            linesByBatch.computeIfAbsent(row.getObject("delivery_batch_id", UUID.class), k -> new ArrayList<>())
                    .add(new DeliveryBatch.Line(row.getObject("id", UUID.class),
                            row.getObject("order_line_id", UUID.class), row.getInt("cartons")));
        });
        Map<UUID, List<DeliveryBatch>> batchesByContract = new LinkedHashMap<>();
        named.query("""
                SELECT id, contract_id, seq, window_start, window_end FROM ordering.delivery_batch
                 WHERE contract_id IN (:ids) ORDER BY contract_id, seq""", of, row -> {
            UUID batchId = row.getObject("id", UUID.class);
            Date start = row.getDate("window_start");
            Date end = row.getDate("window_end");
            batchesByContract.computeIfAbsent(row.getObject("contract_id", UUID.class), k -> new ArrayList<>())
                    .add(new DeliveryBatch(batchId, row.getInt("seq"), start == null ? null : start.toLocalDate(),
                            end == null ? null : end.toLocalDate(), linesByBatch.getOrDefault(batchId, List.of())));
        });
        Map<UUID, List<PlannedInstallment>> planByContract = new HashMap<>();
        named.query("""
                SELECT i.id, i.contract_id, i.seq, i.name, i.milestone, i.percent, i.amount, i.due_days,
                       b.seq AS batch_seq
                  FROM ordering.contract_payment_installment i
                  LEFT JOIN ordering.delivery_batch b ON b.id = i.delivery_batch_id
                 WHERE i.contract_id IN (:ids) ORDER BY i.contract_id, i.seq""", of, row -> {
            int dueDays = row.getInt("due_days");
            Integer due = row.wasNull() ? null : dueDays;
            int batchSeq = row.getInt("batch_seq");
            Integer batch = row.wasNull() ? null : batchSeq;
            planByContract.computeIfAbsent(row.getObject("contract_id", UUID.class), k -> new ArrayList<>())
                    .add(new PlannedInstallment(row.getObject("id", UUID.class), row.getInt("seq"),
                            row.getString("name"), PaymentMilestone.valueOf(row.getString("milestone")),
                            row.getBigDecimal("percent"), new Money(row.getBigDecimal("amount"), Money.VND), due,
                            batch));
        });
        return entities.stream().map(entity -> restore(entity, batchesByContract.getOrDefault(entity.getId(),
                List.of()), planByContract.getOrDefault(entity.getId(), List.of()))).toList();
    }

    private static SalesContract restore(SalesContractJpaEntity e, List<DeliveryBatch> schedule,
                                         List<PlannedInstallment> plan) {
        return SalesContract.restore(e.getId(), e.getContractNumber(), e.getOrderId(), e.getStatus(),
                new ContractParty(e.getSellerName(), e.getSellerTaxCode(), e.getSellerAddress(),
                        e.getSellerRepresentative(), e.getSellerRepresentativeTitle()),
                new ContractParty(e.getBuyerName(), e.getBuyerTaxCode(), e.getBuyerAddress(),
                        e.getBuyerRepresentative(), e.getBuyerRepresentativeTitle()),
                e.getFreeSampleRounds(), schedule, plan, e.getSentAt(), e.getSentBy(), e.getSentDocumentKey(),
                e.getSignedOn(), e.getSignedFileKey(), e.getSignedFileName(), e.getSignedAt(), e.getSignedBy(),
                e.getCancelledAt(), e.getCancelledBy(), e.getCancellationReason(), e.getCompletedAt(),
                e.getVersion()).restoreReturnWindow(e.getReturnWindowDays()).restoreLiquidated(e.getLiquidatedAt())
                .restoreFailedDeliveryReplyDays(e.getFailedDeliveryReplyDays())
                .restoreSalesOwner(e.getSalesOwnerId())
                .restoreCreditReview(e.isCreditReviewPending())
                .restoreAgreement(new ContractAgreement(e.getSpecialTerms(), e.getPenaltyPercent(),
                        e.getQuantityTolerancePercent(), e.getWarrantyMonths(),
                        new ContractAgreement.SellerSigner(e.getSellerSignerName(), e.getSellerSignerTitle(),
                                e.getSellerSignerAuthorizationRef()),
                        new ContractAgreement.BuyerSigner(e.getBuyerSignerName(), e.getBuyerSignerTitle()),
                        e.getShortfallChoiceDays(), e.getFailedDeliveryFeeClause()),
                        e.isNonStandardTerms())
                .restoreSigning(e.getRevision(), e.getSignBy(), e.getCustomerSignedAt(), e.getDrawnUpBy())
                .restoreTermsReview(e.getTermsReview(), e.getTermsReviewNote(), e.getTermsReviewRequestedBy(),
                        e.getTermsReviewRequestedAt(), e.getTermsReviewedBy(), e.getTermsReviewedAt())
                .restoreContentStale(e.getContentStaleSince());
    }
}
