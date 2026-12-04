package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.PlateFeeDefault;
import com.stockflow.order.internal.domain.TaxRates;
import com.stockflow.order.internal.entity.PlateFeeDefaultChangeJpaEntity;
import com.stockflow.order.internal.entity.PlateFeeDefaultChangeJpaEntity.Action;
import com.stockflow.order.internal.entity.PlateFeeDefaultJpaEntity;
import com.stockflow.order.internal.repository.PlateFeeDefaultChangeJpaRepository;
import com.stockflow.order.internal.repository.PlateFeeDefaultJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.ProductSummary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The default plate fees (pricing plan 2026-12-03 section 3; kltn-docs 14 BR-17): the Sales Manager keeps an amount per
 * catalogue product and number of print colours, each create, change and removal logged with who and why; Sales read
 * them, and {@link #lookup} answers what a first-time SKU's plate-fee line would start from.
 *
 * <p>Nothing on the quote reads it yet: the owner has not decided whether the business wants the table (plan question 4),
 * and the plate-fee line is drawn up in the quote module, which another branch is changing. Wiring the lookup into the
 * line that the quote adds is one call where the line is created (see the report of 2026-12-03).</p>
 *
 * <p>The VAT rate a row leaves empty is the STANDARD class rate in force on the day ({@link TaxRates}), read when asked,
 * so no rate is written into code and a temporary reduction applies by itself.</p>
 */
@Service
public class PlateFeeDefaultService implements PlateFeeDefaults {

    private final PlateFeeDefaultJpaRepository defaults;
    private final PlateFeeDefaultChangeJpaRepository changes;
    private final ProductService products;
    private final CustomerSkus customerSkus;
    private final TaxRates taxRates;
    private final IdentityService identity;
    private final Clock clock;

    PlateFeeDefaultService(PlateFeeDefaultJpaRepository defaults, PlateFeeDefaultChangeJpaRepository changes,
                           ProductService products, CustomerSkus customerSkus, TaxRates taxRates,
                           IdentityService identity, Clock clock) {
        this.defaults = defaults;
        this.changes = changes;
        this.products = products;
        this.customerSkus = customerSkus;
        this.taxRates = taxRates;
        this.identity = identity;
        this.clock = clock;
    }

    /**
     * One default as the screen shows it.
     *
     * @param productId      null: every product
     * @param colourCount    null: any number of colours
     * @param taxRatePercent the row's own rate; null when it follows the STANDARD rate
     */
    public record View(UUID id, UUID productId, String productCode, String productName, Integer colourCount,
                       BigDecimal amount, BigDecimal taxRatePercent, long version, Instant updatedAt,
                       String updatedByName) {
    }

    /** One logged change; {@code before} is null on a create, {@code after} on a removal. */
    public record ChangeView(UUID id, UUID plateFeeDefaultId, String action, UUID productId, Integer colourCount,
                             BigDecimal amountBefore, BigDecimal amountAfter, BigDecimal taxRateBefore,
                             BigDecimal taxRateAfter, Instant changedAt, UUID changedById, String changedByName,
                             String note) {
    }

    /**
     * What a SKU's plate-fee line starts from.
     *
     * @param defaultId          the row that applies; null when none does (Sales enter the amount, as before)
     * @param taxRatePercent     the rate the line takes: the row's own, else the STANDARD rate of the day
     * @param taxRateFromDefault whether that rate is the row's own
     */
    public record Lookup(String sku, UUID productId, Integer colourCount, UUID defaultId, BigDecimal amount,
                         BigDecimal taxRatePercent, boolean taxRateFromDefault) {
    }

    @Transactional(readOnly = true)
    public List<View> list() {
        List<PlateFeeDefaultJpaEntity> rows = defaults.findAllOrdered();
        Set<UUID> people = rows.stream().map(PlateFeeDefaultJpaEntity::getUpdatedBy).collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        Map<UUID, ProductSummary> named = new java.util.HashMap<>();
        for (UUID product : rows.stream().map(PlateFeeDefaultJpaEntity::getProductId).filter(Objects::nonNull)
                .collect(Collectors.toCollection(HashSet::new))) {
            products.findById(product).ifPresent(summary -> named.put(product, summary));
        }
        return rows.stream().map(row -> view(row, named.get(row.getProductId()), names.get(row.getUpdatedBy())))
                .toList();
    }

    /**
     * A new default.
     *
     * @throws BusinessException {@code VALIDATION_FAILED} (amount, colours, rate, note); {@code PRODUCT_NOT_FOUND};
     *         {@code PLATE_FEE_DEFAULT_DUPLICATE} when a row already has this product and colours
     */
    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "plate-fee-default", resourceId = "#result?.id()")
    public View create(UUID productId, Integer colourCount, BigDecimal amount, BigDecimal taxRatePercent, String note,
                       UUID actor) {
        Objects.requireNonNull(actor, "actor");
        PlateFeeDefault value = new PlateFeeDefault(Identifiers.newId(), productId, colourCount, amount,
                taxRatePercent, 0);
        String why = note(note);
        ProductSummary product = productId == null ? null : products.findById(productId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCT_NOT_FOUND));
        boolean taken = defaults.findAllOrdered().stream().anyMatch(row -> Objects.equals(row.getProductId(), productId)
                && Objects.equals(row.getColourCount(), colourCount));
        if (taken) {
            throw duplicate();
        }
        PlateFeeDefaultJpaEntity row = new PlateFeeDefaultJpaEntity(value.id(), productId, colourCount,
                value.amount(), value.taxRatePercent(), actor);
        try {
            row = defaults.saveAndFlush(row);
        } catch (DataIntegrityViolationException sameKeyAtOnce) {
            // Two managers adding the same key at the same moment: uk_plate_fee_default_key lets one through.
            throw duplicate();
        }
        changes.save(new PlateFeeDefaultChangeJpaEntity(Identifiers.newId(), Action.CREATE, row, null, null,
                row.getAmount(), row.getTaxRate(), clock.instant(), actor, why));
        return view(row, product, name(actor));
    }

    /**
     * A new amount or rate; logged when either moves, a save that changes nothing writes nothing.
     *
     * @throws BusinessException {@code PLATE_FEE_DEFAULT_NOT_FOUND}; {@code OPTIMISTIC_LOCK} when someone saved since
     *         {@code expectedVersion}; {@code VALIDATION_FAILED}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "plate-fee-default", resourceId = "#id")
    public View update(UUID id, long expectedVersion, BigDecimal amount, BigDecimal taxRatePercent, String note,
                       UUID actor) {
        Objects.requireNonNull(actor, "actor");
        PlateFeeDefaultJpaEntity row = locked(id, expectedVersion);
        PlateFeeDefault after = new PlateFeeDefault(id, row.getProductId(), row.getColourCount(), amount,
                taxRatePercent, row.getVersion());
        String why = note(note);
        BigDecimal amountBefore = row.getAmount();
        BigDecimal rateBefore = row.getTaxRate();
        boolean moved = amountBefore.compareTo(after.amount()) != 0 || !sameRate(rateBefore, after.taxRatePercent());
        if (moved) {
            row.apply(after.amount(), after.taxRatePercent(), actor);
            row = defaults.saveAndFlush(row);
            changes.save(new PlateFeeDefaultChangeJpaEntity(Identifiers.newId(), Action.UPDATE, row, amountBefore,
                    rateBefore, after.amount(), after.taxRatePercent(), clock.instant(), actor, why));
        }
        ProductSummary product = row.getProductId() == null ? null : products.findById(row.getProductId()).orElse(null);
        return view(row, product, name(row.getUpdatedBy()));
    }

    /**
     * Removes a default; the log keeps it.
     *
     * @throws BusinessException {@code PLATE_FEE_DEFAULT_NOT_FOUND}; {@code OPTIMISTIC_LOCK}
     */
    @Transactional
    @Auditable(action = AuditAction.DELETE, resourceType = "plate-fee-default", resourceId = "#id")
    public void delete(UUID id, long expectedVersion, String note, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        PlateFeeDefaultJpaEntity row = locked(id, expectedVersion);
        String why = note(note);
        changes.save(new PlateFeeDefaultChangeJpaEntity(Identifiers.newId(), Action.DELETE, row, row.getAmount(),
                row.getTaxRate(), null, null, clock.instant(), actor, why));
        defaults.delete(row);
    }

    /** The log, newest first. */
    @Transactional(readOnly = true)
    public Page<ChangeView> changes(int page, int size) {
        Page<PlateFeeDefaultChangeJpaEntity> found = changes.findAllByOrderByChangedAtDescIdDesc(Pages.of(page, size));
        Set<UUID> people = found.getContent().stream().map(PlateFeeDefaultChangeJpaEntity::getChangedBy)
                .collect(Collectors.toSet());
        Map<UUID, String> names = people.isEmpty() ? Map.of() : identity.displayNames(people);
        return found.map(c -> new ChangeView(c.getId(), c.getPlateFeeDefaultId(), c.getAction().name(),
                c.getProductId(), c.getColourCount(), c.getAmountBefore(), c.getAmountAfter(), c.getTaxRateBefore(),
                c.getTaxRateAfter(), c.getChangedAt(), c.getChangedBy(), names.get(c.getChangedBy()), c.getNote()));
    }

    /**
     * What a plate-fee line for {@code sku} printed in {@code colourCount} colours starts from: the most specific row
     * that applies. A customer's own SKU is read as its product (13 BR-02); any other SKU knows no product here, so only
     * the rows for every product apply to it.
     *
     * @param colourCount null when not known: only rows for any number of colours apply
     */
    @Transactional(readOnly = true)
    public Lookup lookup(String sku, Integer colourCount) {
        String code = Objects.requireNonNull(sku, "sku").strip();
        UUID product = customerSkus.find(code).map(CustomerSku::productId).orElse(null);
        List<PlateFeeDefaultJpaEntity> candidates = product == null ? defaults.findForEveryProduct()
                : defaults.findCandidates(product);
        Optional<PlateFeeDefault> found = PlateFeeDefault.lookup(candidates.stream().map(PlateFeeDefaultService::value)
                .toList(), product, colourCount);
        BigDecimal ownRate = found.map(PlateFeeDefault::taxRatePercent).orElse(null);
        BigDecimal rate = ownRate != null ? ownRate
                : taxRates.onDay(BusinessCalendar.date(clock.instant())).get(TaxRates.STANDARD);
        return new Lookup(code, product, colourCount, found.map(PlateFeeDefault::id).orElse(null),
                found.map(PlateFeeDefault::amount).orElse(null), rate, ownRate != null);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Read with no number of colours (D132): only the rows for any number of colours apply.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public Prefill prefill(String sku) {
        Lookup found = lookup(sku, null);
        if (found.defaultId() == null) {
            return null;
        }
        return new Prefill(found.amount(), found.taxRateFromDefault() ? found.taxRatePercent() : null);
    }

    private PlateFeeDefaultJpaEntity locked(UUID id, long expectedVersion) {
        PlateFeeDefaultJpaEntity row = defaults.lockById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.PLATE_FEE_DEFAULT_NOT_FOUND));
        if (row.getVersion() != expectedVersion) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK);
        }
        return row;
    }

    private static PlateFeeDefault value(PlateFeeDefaultJpaEntity row) {
        return new PlateFeeDefault(row.getId(), row.getProductId(), row.getColourCount(), row.getAmount(),
                row.getTaxRate(), row.getVersion());
    }

    private static String note(String note) {
        return PlateFeeDefault.note(note);
    }

    private static boolean sameRate(BigDecimal a, BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    private static BusinessException duplicate() {
        return new BusinessException(ErrorCode.PLATE_FEE_DEFAULT_DUPLICATE);
    }

    private String name(UUID user) {
        return user == null ? null : identity.displayNames(Set.of(user)).get(user);
    }

    private static View view(PlateFeeDefaultJpaEntity row, ProductSummary product, String updatedByName) {
        return new View(row.getId(), row.getProductId(), product == null ? null : product.code(),
                product == null ? null : product.name(), row.getColourCount(), row.getAmount(), row.getTaxRate(),
                row.getVersion(), row.getLastModifiedAt() != null ? row.getLastModifiedAt() : row.getCreatedAt(),
                updatedByName);
    }
}
