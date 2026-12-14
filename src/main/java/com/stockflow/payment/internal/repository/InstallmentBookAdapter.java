package com.stockflow.payment.internal.repository;

import com.stockflow.common.persistence.Specs;
import com.stockflow.payment.internal.domain.Installment;
import com.stockflow.payment.internal.domain.InstallmentBook;
import com.stockflow.payment.internal.domain.InstallmentStatus;
import com.stockflow.payment.internal.domain.PaymentReceipt;
import com.stockflow.payment.internal.domain.PaymentReceiptStatus;
import com.stockflow.payment.internal.domain.ReceiptFilter;
import com.stockflow.payment.internal.entity.InstallmentJpaEntity;
import com.stockflow.payment.internal.entity.PaymentReceiptJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import org.hibernate.query.criteria.HibernateCriteriaBuilder;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@link InstallmentBook} and {@link InstallmentSearch} over {@code payment.installment}, {@code payment_receipt} and
 * {@code payment_receipt_line}.
 *
 * <p>A lock refreshes what it locked ({@code EntityManager.refresh} with {@code PESSIMISTIC_WRITE}): an installment
 * already in the persistence context would otherwise come back as it was read before the lock, and the lock would
 * guard nothing (CLAUDE.md §4, {@code findByIdForUpdate}). Receipt lines are plain rows written with their receipt and
 * never changed, so they are inserted and read with SQL rather than mapped.</p>
 */
@Repository
class InstallmentBookAdapter implements InstallmentBook, InstallmentSearch {

    private final InstallmentJpaRepository installments;
    private final PaymentReceiptJpaRepository receipts;
    private final EntityManager entityManager;

    InstallmentBookAdapter(InstallmentJpaRepository installments, PaymentReceiptJpaRepository receipts,
                           EntityManager entityManager) {
        this.installments = installments;
        this.receipts = receipts;
        this.entityManager = entityManager;
    }

    // ---- installments -----------------------------------------------------------------------------------------------

    @Override
    public Installment save(Installment i) {
        InstallmentJpaEntity entity = installments.findById(i.id()).orElseGet(() -> new InstallmentJpaEntity(i.id(),
                i.contractId(), i.contractInstallmentId(), i.orderId(), i.customerId(), i.contractNumber(),
                i.orderNumber(), i.seq(), i.name(), i.milestone(), i.deliveryBatchId(), i.deliveryBatchSeq(),
                i.amount(), i.currency(), i.dueDays()));
        entity.applySplit(i.amount(), i.splitRole(), i.parentInstallmentId(), i.dueBasis());
        entity.apply(i.paidAmount(), i.reducedAmount(), i.reachedAt(), i.dueDate(), i.status(), i.paidAt(),
                i.cancelledAt());
        return toDomain(installments.saveAndFlush(entity));
    }

    @Override
    public Optional<Installment> find(UUID id) {
        return installments.findById(id).map(InstallmentBookAdapter::toDomain);
    }

    @Override
    public List<Installment> ofOrder(UUID orderId) {
        return installments.findByOrderIdOrderBySeqAsc(orderId).stream().map(InstallmentBookAdapter::toDomain).toList();
    }

    @Override
    public List<Installment> findAll(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return installments.findAllById(ids.stream().filter(Objects::nonNull).distinct().toList()).stream()
                .map(InstallmentBookAdapter::toDomain).toList();
    }

    @Override
    public List<Installment> ofOrders(Collection<UUID> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return List.of();
        }
        return installments.findByOrderIdInOrderByOrderIdAscSeqAsc(orderIds).stream()
                .map(InstallmentBookAdapter::toDomain).toList();
    }

    @Override
    public List<Installment> lockOfOrder(UUID orderId) {
        @SuppressWarnings("unchecked")
        List<UUID> ids = entityManager.createNativeQuery(
                        "SELECT id FROM payment.installment WHERE order_id = :order ORDER BY id")
                .setParameter("order", orderId)
                .getResultList();
        return lock(ids);
    }

    @Override
    public List<Installment> lock(Collection<UUID> ids) {
        return ids.stream().filter(Objects::nonNull).distinct().sorted()
                .map(id -> entityManager.find(InstallmentJpaEntity.class, id))
                .filter(Objects::nonNull)
                .map(entity -> {
                    entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
                    return toDomain(entity);
                })
                .toList();
    }

    @Override
    public boolean opened(UUID contractId) {
        return installments.existsByContractId(contractId);
    }

    @Override
    public BigDecimal afterDeliveryUnpaid(UUID customerId) {
        return decimal(entityManager.createNativeQuery("""
                        SELECT COALESCE(SUM(amount - reduced_amount - paid_amount), 0) FROM payment.installment
                         WHERE customer_id = :customer
                           AND milestone IN ('AFTER_DELIVERY', 'CANCELLATION_FEE', 'FAILED_TRIP_FEE',
                                             'ADDRESS_CHANGE_FEE')
                           AND status NOT IN ('PAID', 'CANCELLED')""")
                .setParameter("customer", customerId)
                .getSingleResult());
    }

    @Override
    public Overdue overdue(UUID customerId, LocalDate today) {
        // The same test as Installment.overdue and payment.installment_is_overdue: past its due day, still owing.
        Object[] row = (Object[]) entityManager.createNativeQuery("""
                        SELECT COALESCE(SUM(amount - reduced_amount - paid_amount), 0), MIN(due_date)
                          FROM payment.installment
                         WHERE customer_id = :customer AND due_date < :today
                           AND status NOT IN ('PAID', 'CANCELLED')""")
                .setParameter("customer", customerId)
                .setParameter("today", today)
                .getSingleResult();
        return new Overdue(decimal(row[0]), localDate(row[1]));
    }

    @Override
    public Map<UUID, Owing> owing(Collection<UUID> customerIds, LocalDate today) {
        if (customerIds == null || customerIds.isEmpty()) {
            return Map.of();
        }
        // afterDeliveryUnpaid and overdue above as two FILTERs of one pass, grouped by customer: the rows both read are
        // the installments not PAID or CANCELLED, so the outer WHERE is theirs and each FILTER is the rest of one.
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT customer_id,
                               COALESCE(SUM(amount - reduced_amount - paid_amount) FILTER (WHERE milestone IN
                                   ('AFTER_DELIVERY', 'CANCELLATION_FEE', 'FAILED_TRIP_FEE',
                                    'ADDRESS_CHANGE_FEE')), 0),
                               COALESCE(SUM(amount - reduced_amount - paid_amount) FILTER (WHERE due_date < :today), 0),
                               MIN(due_date) FILTER (WHERE due_date < :today)
                          FROM payment.installment
                         WHERE customer_id IN (:customers)
                           AND status NOT IN ('PAID', 'CANCELLED')
                         GROUP BY customer_id""")
                .setParameter("customers", customerIds)
                .setParameter("today", today)
                .getResultList();
        return rows.stream().collect(Collectors.toMap(row -> (UUID) row[0],
                row -> new Owing(decimal(row[1]), new Overdue(decimal(row[2]), localDate(row[3])))));
    }

    @Override
    public boolean markOverdueAnnounced(UUID installmentId, LocalDate dueDate) {
        return entityManager.createNativeQuery("""
                        UPDATE payment.installment SET overdue_announced_for = :due
                         WHERE id = (SELECT id FROM payment.installment
                                      WHERE id = :id AND due_date = :due AND status IN ('DUE', 'PARTIALLY_PAID')
                                        AND overdue_announced_for IS DISTINCT FROM :due
                                        FOR UPDATE SKIP LOCKED)""")
                .setParameter("due", dueDate)
                .setParameter("id", installmentId)
                .executeUpdate() == 1;
    }

    // ---- receipts ---------------------------------------------------------------------------------------------------

    @Override
    public PaymentReceipt record(PaymentReceipt r) {
        PaymentReceiptJpaEntity fresh = new PaymentReceiptJpaEntity(r.id(), r.customerId(), r.reference(),
                r.receivedOn(), r.amount(), r.currency(), r.note(), r.recordedBy(), r.recordedAt());
        if (r.kind() == PaymentReceipt.Kind.OFFSET) {
            fresh.offset(r.customerCreditId());
        }
        PaymentReceiptJpaEntity entity = receipts.saveAndFlush(fresh);
        for (PaymentReceipt.Line line : r.lines()) {
            entityManager.createNativeQuery("""
                            INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
                            VALUES (:id, :receipt, :installment, :amount)""")
                    .setParameter("id", line.id())
                    .setParameter("receipt", r.id())
                    .setParameter("installment", line.installmentId())
                    .setParameter("amount", line.amount())
                    .executeUpdate();
        }
        return toDomain(entity, r.lines());
    }

    @Override
    public PaymentReceipt saveVoided(PaymentReceipt r) {
        PaymentReceiptJpaEntity entity = receipts.findById(r.id())
                .orElseThrow(() -> new IllegalStateException("No receipt " + r.id()));
        entity.voided(r.voidedBy(), r.voidedAt(), r.voidReason());
        return toDomain(receipts.saveAndFlush(entity), r.lines());
    }

    @Override
    public Optional<PaymentReceipt> findReceipt(UUID id) {
        return receipts.findById(id).map(entity -> toDomain(entity, linesOf(List.of(id)).getOrDefault(id, List.of())));
    }

    @Override
    public Optional<PaymentReceipt> lockReceipt(UUID id) {
        PaymentReceiptJpaEntity entity = entityManager.find(PaymentReceiptJpaEntity.class, id);
        if (entity == null) {
            return Optional.empty();
        }
        entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
        return Optional.of(toDomain(entity, linesOf(List.of(id)).getOrDefault(id, List.of())));
    }

    @Override
    public boolean referenceInUse(String reference) {
        // Receipts only: the money ledger's transfers and payments, which this also looked through, are gone (4B-11).
        return receipts.existsByReferenceNormalizedAndStatus(PaymentReceipt.normalize(reference),
                PaymentReceiptStatus.RECORDED);
    }

    @Override
    public List<ReceiptOfInstallment> receiptsOf(UUID installmentId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT r.id, r.reference, r.received_on, l.amount, r.status, r.recorded_at
                          FROM payment.payment_receipt_line l
                          JOIN payment.payment_receipt r ON r.id = l.receipt_id
                         WHERE l.installment_id = :installment
                         ORDER BY r.recorded_at, r.id""")
                .setParameter("installment", installmentId)
                .getResultList();
        return rows.stream().map(row -> new ReceiptOfInstallment((UUID) row[0], (String) row[1], localDate(row[2]),
                decimal(row[3]), PaymentReceiptStatus.valueOf((String) row[4]), instant(row[5]))).toList();
    }

    // ---- search -----------------------------------------------------------------------------------------------------

    @Override
    public Page<Installment> installments(InstallmentFilter filter, Pageable pageable) {
        return installments.findAll(specOf(filter), pageable).map(InstallmentBookAdapter::toDomain);
    }

    /**
     * One statement, the batch ids alone (no entity is loaded): the same predicate as {@link #installments}, so the
     * candidates are exactly the batches the list could show.
     */
    @Override
    public java.util.Set<UUID> batchesOf(InstallmentFilter filter) {
        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<UUID> query = cb.createQuery(UUID.class);
        Root<InstallmentJpaEntity> root = query.from(InstallmentJpaEntity.class);
        var matching = specOf(filter.leavingOut(null)).toPredicate(root, query, cb);
        var tied = cb.isNotNull(root.get("deliveryBatchId"));
        query.select(root.get("deliveryBatchId")).distinct(true)
                .where(matching == null ? tied : cb.and(matching, tied));
        return java.util.Set.copyOf(entityManager.createQuery(query).getResultList());
    }

    private Specification<InstallmentJpaEntity> specOf(InstallmentFilter filter) {
        return Specification
                .<InstallmentJpaEntity>where(Specs.eq("customerId", filter.customerId()))
                .and(Specs.eq("orderId", filter.orderId()))
                .and(Specs.eq("status", filter.status()))
                .and(Specs.eq("milestone", filter.milestone()))
                .and(filter.dueBefore() == null ? null
                        : (root, query, cb) -> cb.lessThan(root.get("dueDate"), filter.dueBefore()))
                .and(filter.dueFrom() == null ? null
                        : (root, query, cb) -> cb.greaterThanOrEqualTo(root.get("dueDate"), filter.dueFrom()))
                .and(filter.reached() == null ? null : (root, query, cb) -> filter.reached()
                        ? cb.isNotNull(root.get("reachedAt")) : cb.isNull(root.get("reachedAt")))
                .and(filter.overdueOn() == null ? null : overdue(filter.overdueOn(), filter.overdue()))
                // Specs.in: null is any customer, empty is none - a search that matched no customer finds nothing,
                // unless the term is in a contract or order number.
                .and(customersOrNumbers(filter.customerIds(), filter.search()))
                // Role screens Q-9: the caller's own customers narrow whatever the rest found (null: any).
                .and(Specs.in("customerId", filter.responsibleTo()))
                .and(filter.outstanding() == null ? null : outstanding(filter.outstanding()))
                .and(Boolean.TRUE.equals(filter.owing()) ? owing() : null)
                .and(Boolean.TRUE.equals(filter.unannounced()) ? (root, query, cb) -> cb.or(
                        cb.isNull(root.get("overdueAnnouncedFor")),
                        cb.notEqual(root.get("overdueAnnouncedFor"), root.get("dueDate"))) : null)
                .and(filter.notOfBatches() == null ? null : (root, query, cb) -> cb.or(
                        cb.isNull(root.get("deliveryBatchId")),
                        cb.not(root.get("deliveryBatchId").in(filter.notOfBatches()))));
    }

    /**
     * The accountant's search ({@link InstallmentSearch.InstallmentFilter}): one of {@code customerIds}, or a contract
     * or order number containing {@code search}. Without a term, {@code customerIds} alone; without customers, the
     * term alone.
     */
    private static Specification<InstallmentJpaEntity> customersOrNumbers(Collection<UUID> customerIds,
                                                                          String search) {
        if (search == null) {
            return Specs.in("customerId", customerIds);
        }
        Specification<InstallmentJpaEntity> numbers = Specification
                .<InstallmentJpaEntity>where(Specs.contains("contractNumber", search))
                .or(Specs.contains("orderNumber", search));
        return customerIds == null || customerIds.isEmpty() ? numbers
                : Specification.<InstallmentJpaEntity>where(Specs.in("customerId", customerIds)).or(numbers);
    }

    /**
     * Still owing exactly {@code amount}: {@link Installment#outstanding} as a predicate - the amount less what was paid
     * and taken off, zero for a cancelled one - so the filter keeps the rows whose {@code outstanding} the list shows
     * equal to it.
     */
    private static Specification<InstallmentJpaEntity> outstanding(BigDecimal amount) {
        return (root, query, cb) -> cb.equal(cb.<BigDecimal>selectCase()
                .when(cb.equal(root.get("status"), InstallmentStatus.CANCELLED), BigDecimal.ZERO)
                .otherwise(cb.diff(cb.diff(root.<BigDecimal>get("amount"), root.<BigDecimal>get("paidAmount")),
                        root.<BigDecimal>get("reducedAmount"))), amount);
    }

    /**
     * Due and still owed ({@link InstallmentSearch.InstallmentFilter}): its milestone came and it is DUE or
     * PARTIALLY_PAID. PAID and CANCELLED owe nothing; NOT_DUE has no milestone that came.
     */
    private static Specification<InstallmentJpaEntity> owing() {
        return (root, query, cb) -> cb.and(cb.isNotNull(root.get("reachedAt")),
                root.get("status").in(InstallmentStatus.DUE, InstallmentStatus.PARTIALLY_PAID));
    }

    /**
     * Overdue on {@code day}, or not: past its due day and still owing - the test of {@code Installment.overdue}, as a
     * predicate, since overdue is no status to filter by.
     */
    private static Specification<InstallmentJpaEntity> overdue(LocalDate day, boolean wanted) {
        return (root, query, cb) -> {
            var settled = root.get("status").in(InstallmentStatus.PAID, InstallmentStatus.CANCELLED);
            // Not overdue is spelt out rather than negated: an installment with no due day compares as NULL, and
            // NOT NULL would leave it out of both readings.
            return wanted ? cb.and(cb.lessThan(root.get("dueDate"), day), cb.not(settled))
                    : cb.or(cb.isNull(root.get("dueDate")), cb.greaterThanOrEqualTo(root.get("dueDate"), day), settled);
        };
    }

    @Override
    public Page<PaymentReceipt> receipts(ReceiptFilter filter, Pageable pageable) {
        Page<PaymentReceiptJpaEntity> page = receipts.findAll(matching(filter), pageable);
        // One query for the lines of the whole page.
        Map<UUID, List<PaymentReceipt.Line>> lines = linesOf(page.map(PaymentReceiptJpaEntity::getId).getContent());
        return page.map(entity -> toDomain(entity, lines.getOrDefault(entity.getId(), List.of())));
    }

    @Override
    public List<ReceiptTotal> recordedTotals(ReceiptFilter filter) {
        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Object[]> query = cb.createQuery(Object[].class);
        Root<PaymentReceiptJpaEntity> root = query.from(PaymentReceiptJpaEntity.class);
        Specification<PaymentReceiptJpaEntity> recorded = matching(filter)
                .and(Specs.eq("status", PaymentReceiptStatus.RECORDED));
        query.multiselect(root.get("currency"), cb.count(root), cb.sum(root.<BigDecimal>get("amount")))
                .where(recorded.toPredicate(root, query, cb))
                .groupBy(root.get("currency"))
                .orderBy(cb.asc(root.get("currency")));
        return entityManager.createQuery(query).getResultList().stream()
                .map(row -> new ReceiptTotal((String) row[0], ((Number) row[1]).longValue(), decimal(row[2])))
                .toList();
    }

    /**
     * The receipts a filter matches, for the list and its totals alike: the same predicate, so the sum shown above the
     * list is the sum of its rows.
     */
    private static Specification<PaymentReceiptJpaEntity> matching(ReceiptFilter filter) {
        return Specification
                .<PaymentReceiptJpaEntity>where(Specs.eq("customerId", filter.customerId()))
                .and(Specs.eq("status", filter.status()))
                // Normalised as BR-03 compares: "ft 26111abc" finds the receipt recorded as "FT26111ABC".
                .and(Specs.eq("referenceNormalized", filter.normalizedReference()))
                .and(filter.receivedFrom() == null ? null
                        : (root, query, cb) -> cb.greaterThanOrEqualTo(root.get("receivedOn"), filter.receivedFrom()))
                .and(filter.receivedTo() == null ? null
                        : (root, query, cb) -> cb.lessThanOrEqualTo(root.get("receivedOn"), filter.receivedTo()))
                .and(filter.search() == null ? null : searched(filter));
    }

    /**
     * The accountant's search box on receipts ({@link ReceiptFilter#search}): one of the customers the term matched, or
     * a line paying an installment whose contract or order number contains it. The lines are plain rows with no entity
     * (see the class comment), so the second half is {@link #lineNumberMatches} as a SQL fragment - the same one the
     * export's {@code WHERE} uses, so the list, its total and its file keep matching the same receipts.
     */
    private static Specification<PaymentReceiptJpaEntity> searched(ReceiptFilter filter) {
        String pattern = filter.searchPattern();
        Specification<PaymentReceiptJpaEntity> numbers = (root, query, cb) -> {
            HibernateCriteriaBuilder hcb = (HibernateCriteriaBuilder) cb;
            return hcb.isTrue(hcb.sql(lineNumberMatches("?", "?"), Boolean.class, root.get("id"),
                    hcb.literal(pattern), hcb.literal(pattern)));
        };
        return filter.searchCustomers().isEmpty() ? numbers
                : Specification.<PaymentReceiptJpaEntity>where(Specs.in("customerId", filter.searchCustomers()))
                .or(numbers);
    }

    /**
     * SQL true when a line of receipt {@code receipt} paid an installment whose contract or order number, lowered,
     * is {@code LIKE} {@code pattern} ({@link ReceiptFilter#searchPattern}, backslash the escape). Both arguments are
     * placeholders or column references, never a value: the caller binds the pattern. The numbers are ASCII, so
     * {@code lower} folds them whatever the database's locale. {@code uk_payment_receipt_line (receipt_id, ...)}
     * finds a receipt's lines.
     */
    static String lineNumberMatches(String receipt, String pattern) {
        return ("EXISTS (SELECT 1 FROM payment.payment_receipt_line sl JOIN payment.installment si"
                + " ON si.id = sl.installment_id WHERE sl.receipt_id = %s AND (lower(si.contract_number) LIKE %s"
                + " ESCAPE '\\' OR lower(si.order_number) LIKE %s ESCAPE '\\'))").formatted(receipt, pattern, pattern);
    }

    private Map<UUID, List<PaymentReceipt.Line>> linesOf(List<UUID> receiptIds) {
        if (receiptIds.isEmpty()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                        SELECT id, receipt_id, installment_id, amount FROM payment.payment_receipt_line
                         WHERE receipt_id IN (:receipts) ORDER BY created_at, id""")
                .setParameter("receipts", receiptIds)
                .getResultList();
        return rows.stream().collect(Collectors.groupingBy(row -> (UUID) row[1], Collectors.mapping(
                row -> new PaymentReceipt.Line((UUID) row[0], (UUID) row[2], decimal(row[3])), Collectors.toList())));
    }

    // ---- mapping ----------------------------------------------------------------------------------------------------

    private static Installment toDomain(InstallmentJpaEntity e) {
        return new Installment(e.getId(), e.getContractId(), e.getContractInstallmentId(), e.getOrderId(),
                e.getCustomerId(), e.getContractNumber(), e.getOrderNumber(), e.getSeq(), e.getName(),
                e.getMilestone(), e.getDeliveryBatchId(), e.getDeliveryBatchSeq(), e.getAmount(), e.getPaidAmount(),
                e.getReducedAmount(), e.getCurrency(), e.getDueDays(), e.getReachedAt(), e.getDueDate(),
                e.getStatus(), e.getPaidAt(), e.getCancelledAt(), e.getVersion(), e.getSplitRole(),
                e.getParentInstallmentId(), e.getDueBasis());
    }

    private static PaymentReceipt toDomain(PaymentReceiptJpaEntity e, List<PaymentReceipt.Line> lines) {
        return new PaymentReceipt(e.getId(), e.getCustomerId(), e.getReference(), e.getReceivedOn(), e.getAmount(),
                e.getCurrency(), e.getNote(), e.getStatus(), e.getRecordedBy(), e.getRecordedAt(), e.getVoidedBy(),
                e.getVoidedAt(), e.getVoidReason(), lines, e.getVersion(), e.getKind(), e.getCustomerCreditId());
    }

    private static BigDecimal decimal(Object value) {
        return value instanceof BigDecimal d ? d : new BigDecimal(value.toString());
    }

    private static LocalDate localDate(Object value) {
        return switch (value) {
            case null -> null;
            case LocalDate d -> d;
            case java.sql.Date d -> d.toLocalDate();
            default -> LocalDate.parse(value.toString());
        };
    }

    private static Instant instant(Object value) {
        return switch (value) {
            case null -> null;
            case Instant i -> i;
            case OffsetDateTime o -> o.toInstant();
            case java.sql.Timestamp t -> t.toInstant();
            default -> Instant.parse(value.toString());
        };
    }
}
