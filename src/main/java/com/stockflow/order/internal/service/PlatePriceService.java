package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.contracts.PlatePriceSaved;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.PlatePrice;
import com.stockflow.order.internal.entity.PlatePriceChangeJpaEntity;
import com.stockflow.order.internal.entity.PlatePriceJpaEntity;
import com.stockflow.order.internal.repository.PlatePriceChangeJpaRepository;
import com.stockflow.order.internal.repository.PlatePriceJpaRepository;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.product.api.PrintProductTypeSummary;
import com.stockflow.product.api.PrintProductTypes;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The plate price list "Bảng giá khuôn" (owner decision 23/12/2026): the price of ONE plate by print method, optionally
 * by print product type too, kept by the Sales Manager with its history. Plate sets cost it times their plates
 * ({@link PlateSetService}); nobody types a set's cost at an approval or a remake any more.
 *
 * <p><b>Locks.</b> A save or a removal holds the exclusive lock {@code plate-price:<method>} to its commit, so the sets
 * being born, which read under the shared one, are either priced by what was there before and found afterwards, or wait
 * and read the new price. It never asks for a plate set's lock: the sets are priced after the commit
 * ({@link PlatePriceSavedListener}). The version sent is checked under the lock, so of two managers saving the same
 * price at once the second is told it changed.</p>
 */
@Service
public class PlatePriceService {

    /** The whole list: every print method with its prices, and the print product types a price may be set for. */
    @Schema(name = "PlatePriceList")
    public record ListView(List<MethodView> methods, List<ProductTypeView> productTypes) {
    }

    /**
     * @param waitingSets live plate sets of the method that cannot be charged yet: they have plates and no price
     * @param general     the price for every product type; null when there is none
     */
    @Schema(name = "PlatePriceMethod")
    public record MethodView(String code, String name, String status, String plateReuse, int waitingSets,
                             PriceView general, List<TypePriceView> byProductType) {
    }

    @Schema(name = "PlatePriceGeneral")
    public record PriceView(UUID id, BigDecimal unitPrice, long version, Instant updatedAt, String updatedByName) {
    }

    @Schema(name = "PlatePriceByProductType")
    public record TypePriceView(UUID id, UUID productTypeId, String productTypeName, BigDecimal unitPrice, long version,
                                Instant updatedAt, String updatedByName) {
    }

    @Schema(name = "PlatePriceProductType")
    public record ProductTypeView(UUID id, String code, String name, String shape, String status) {
    }

    @Schema(name = "PlatePriceChange")
    public record ChangeView(UUID id, String action, String methodCode, String methodName, UUID productTypeId,
                             String productTypeName, BigDecimal unitPriceBefore, BigDecimal unitPriceAfter,
                             String note, Instant changedAt, String changedByName) {
    }

    /** @param version the version read; null to create the price */
    public record PutCommand(String methodCode, UUID productTypeId, BigDecimal unitPrice, Long version, String note) {
    }

    private final PlatePriceJpaRepository prices;
    private final PlatePriceChangeJpaRepository changes;
    private final PlatePricing pricing;
    private final PlateUsageQuery usage;
    private final PrintMethods printMethods;
    private final PrintProductTypes printProductTypes;
    private final IdentityService identity;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    @SuppressWarnings("java:S107") // the collaborators of the price list
    PlatePriceService(PlatePriceJpaRepository prices, PlatePriceChangeJpaRepository changes, PlatePricing pricing,
                      PlateUsageQuery usage, PrintMethods printMethods, PrintProductTypes printProductTypes,
                      IdentityService identity, ApplicationEventPublisher events, Clock clock) {
        this.prices = prices;
        this.changes = changes;
        this.pricing = pricing;
        this.usage = usage;
        this.printMethods = printMethods;
        this.printProductTypes = printProductTypes;
        this.identity = identity;
        this.events = events;
        this.clock = clock;
    }

    /** Every print method, INACTIVE ones too - their plates are still printed with - with its prices or none. */
    @Transactional(readOnly = true)
    public ListView list() {
        List<PlatePriceJpaEntity> rows = prices.findAll();
        Map<String, List<PlatePriceJpaEntity>> byMethod = rows.stream()
                .collect(Collectors.groupingBy(PlatePriceJpaEntity::getMethodCode));
        List<PrintProductTypeSummary> types = printProductTypes.all().stream()
                .sorted(Comparator.comparingInt(PrintProductTypeSummary::sortOrder)
                        .thenComparing(PrintProductTypeSummary::code)).toList();
        Map<UUID, PrintProductTypeSummary> typeById = types.stream()
                .collect(Collectors.toMap(PrintProductTypeSummary::id, Function.identity()));
        Map<UUID, String> names = names(rows.stream().map(PlatePriceJpaEntity::getUpdatedBy)
                .collect(Collectors.toSet()));
        Map<String, Integer> waiting = usage.waitingForPrice();
        List<MethodView> methods = new ArrayList<>();
        for (PrintMethodSummary method : printMethods.all()) {
            PriceView general = null;
            List<PlatePriceJpaEntity> ofType = new ArrayList<>();
            for (PlatePriceJpaEntity row : byMethod.getOrDefault(method.code(), List.of())) {
                if (row.getPrintProductTypeId() == null) {
                    general = new PriceView(row.getId(), row.getUnitPrice(), row.getVersion(), changedAt(row),
                            names.get(row.getUpdatedBy()));
                } else {
                    ofType.add(row);
                }
            }
            ofType.sort(Comparator.comparingInt(row -> types.indexOf(typeById.get(row.getPrintProductTypeId()))));
            methods.add(new MethodView(method.code(), method.name(), method.status(), method.plateReuse(),
                    waiting.getOrDefault(method.code(), 0), general, ofType.stream().map(row -> new TypePriceView(
                            row.getId(), row.getPrintProductTypeId(), nameOf(typeById, row.getPrintProductTypeId()),
                            row.getUnitPrice(), row.getVersion(), changedAt(row), names.get(row.getUpdatedBy())))
                            .toList()));
        }
        return new ListView(methods, types.stream().map(t -> new ProductTypeView(t.id(), t.code(), t.name(), t.shape(),
                t.status())).toList());
    }

    /**
     * Saves the price of a method, for every type or for one: created with no version, changed with the version read.
     * The sets waiting for it, and those nobody pays yet, take it once this has committed.
     *
     * @throws BusinessException {@code PLATE_PRICE_INVALID}; {@code PRINT_METHOD_NOT_FOUND};
     *         {@code PRINT_PRODUCT_TYPE_NOT_FOUND}; {@code OPTIMISTIC_LOCK} when it was created, changed or removed since
     *         it was read
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "plate-price", resourceId = "#command.methodCode()")
    public ListView put(PutCommand command, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        BigDecimal unitPrice = PlatePrice.requireUnitPrice(command.unitPrice());
        String note = note(command.note());
        String methodCode = printMethods.methodByCode(command.methodCode()).map(PrintMethodSummary::code)
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_METHOD_NOT_FOUND,
                        "Print method " + command.methodCode() + " not found"));
        if (command.productTypeId() != null && printProductTypes.find(command.productTypeId()).isEmpty()) {
            throw new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_NOT_FOUND,
                    "Print product type " + command.productTypeId() + " not found");
        }
        pricing.lockForSaving(methodCode);
        PlatePriceJpaEntity row = (command.productTypeId() == null
                ? prices.findByMethodCodeAndPrintProductTypeIdIsNull(methodCode)
                : prices.findByMethodCodeAndPrintProductTypeId(methodCode, command.productTypeId())).orElse(null);
        requireVersion(row == null ? null : row.getVersion(), command.version());
        BigDecimal before = row == null ? null : row.getUnitPrice();
        if (before != null && before.compareTo(unitPrice) == 0) {
            return list();
        }
        if (row == null) {
            row = new PlatePriceJpaEntity(Identifiers.newId(), methodCode, command.productTypeId(), unitPrice, actor);
        } else {
            row.apply(unitPrice, actor);
        }
        row = prices.saveAndFlush(row);
        changes.saveAndFlush(new PlatePriceChangeJpaEntity(Identifiers.newId(), row, before, unitPrice, note, actor,
                clock.instant()));
        events.publishEvent(new PlatePriceSaved(methodCode, command.productTypeId(), actor));
        return list();
    }

    /**
     * Removes a price. No set changes: those it priced keep their cost, and the next ones take the method's general
     * price, or none.
     *
     * @throws BusinessException {@code PLATE_PRICE_NOT_FOUND}; {@code OPTIMISTIC_LOCK}
     */
    @Transactional
    @Auditable(action = AuditAction.DELETE, resourceType = "plate-price", resourceId = "#id")
    public ListView delete(UUID id, long version, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        // The method first, without loading the row: its version is checked as it is once the lock is held.
        pricing.lockForSaving(prices.methodCodeOf(id).orElseThrow(() -> notFound(id)));
        PlatePriceJpaEntity row = prices.findById(id).orElseThrow(() -> notFound(id));
        requireVersion(row.getVersion(), version);
        prices.delete(row);
        prices.flush();
        changes.saveAndFlush(new PlatePriceChangeJpaEntity(Identifiers.newId(), row, row.getUnitPrice(), null, null,
                actor, clock.instant()));
        return list();
    }

    /** The history of the list, newest first. */
    @Transactional(readOnly = true)
    public Page<ChangeView> changes(Pageable pageable) {
        Page<PlatePriceChangeJpaEntity> page = changes.newestFirst(pageable);
        Map<UUID, String> names = names(page.getContent().stream().map(PlatePriceChangeJpaEntity::getChangedBy)
                .collect(Collectors.toSet()));
        Map<String, String> methods = printMethods.all().stream()
                .collect(Collectors.toMap(PrintMethodSummary::code, PrintMethodSummary::name));
        Map<UUID, PrintProductTypeSummary> types = printProductTypes.all().stream()
                .collect(Collectors.toMap(PrintProductTypeSummary::id, Function.identity()));
        return page.map(c -> new ChangeView(c.getId(), c.getAction(), c.getMethodCode(),
                methods.getOrDefault(c.getMethodCode(), c.getMethodCode()), c.getPrintProductTypeId(),
                nameOf(types, c.getPrintProductTypeId()), c.getUnitPriceBefore(), c.getUnitPriceAfter(), c.getNote(),
                c.getChangedAt(), names.get(c.getChangedBy())));
    }

    private Map<UUID, String> names(Set<UUID> people) {
        return people.isEmpty() ? Map.of() : identity.displayNames(people);
    }

    private static String nameOf(Map<UUID, PrintProductTypeSummary> types, UUID id) {
        PrintProductTypeSummary type = id == null ? null : types.get(id);
        return type == null ? null : type.name();
    }

    private static Instant changedAt(PlatePriceJpaEntity row) {
        return row.getLastModifiedAt() == null ? row.getCreatedAt() : row.getLastModifiedAt();
    }

    /** Null on either side means "there is no price": creating one that exists, or changing one gone, is stale. */
    private static void requireVersion(Long stored, Long sent) {
        if (!Objects.equals(stored, sent)) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "The plate price changed meanwhile (version "
                    + stored + ", not " + sent + ")");
        }
    }

    private static String note(String note) {
        String stripped = note == null || note.isBlank() ? null : note.strip();
        if (stripped != null && stripped.length() > 500) {
            throw PlatePrice.invalid("note", "Size", "The note is at most 500 characters");
        }
        return stripped;
    }

    private static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.PLATE_PRICE_NOT_FOUND, "Plate price " + id + " not found");
    }
}
