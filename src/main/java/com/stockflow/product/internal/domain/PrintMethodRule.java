package com.stockflow.product.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * A matrix cell ({@code product.print_method_rules}): its print method prints on one print product type in one layout,
 * with the colour limit and geometry it declares. Part of the {@link PrintMethod} aggregate, as the database says
 * ({@code fk_print_method_rules_method ON DELETE CASCADE}); its key (type, layout) never changes, only its values.
 *
 * <p>{@code shape} is the type's, copied so the geometry can be checked here as {@code ck_print_method_rules_frame}
 * and {@code _seam} check it there; {@code fk_print_method_rules_type} keeps the copy true. The safe margins and the
 * bleed are never absent on a cell (0 = none): an exception's null means "the cell's", and the cell is where that
 * ends.</p>
 */
public final class PrintMethodRule {

    private final UUID id;
    private final UUID printProductTypeId;
    private final PrintShape shape;
    private final PrintLayout layout;
    private PrintCellValues values;
    private final long version;

    /** Rehydration from storage, and a new cell through {@link PrintMethod#putCell}. */
    public PrintMethodRule(UUID id, UUID printProductTypeId, PrintShape shape, PrintLayout layout,
                           PrintCellValues values, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.printProductTypeId = Objects.requireNonNull(printProductTypeId, "printProductTypeId");
        this.shape = Objects.requireNonNull(shape, "shape");
        this.layout = Objects.requireNonNull(layout, "layout");
        this.values = requireValid(shape, layout, values);
        this.version = version;
    }

    void change(long expectedVersion, PrintCellValues values) {
        if (expectedVersion != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Matrix cell %s changed meanwhile (version %d, action based on %d)"
                            .formatted(id, version, expectedVersion));
        }
        this.values = requireValid(shape, layout, values);
    }

    private static PrintCellValues requireValid(PrintShape shape, PrintLayout layout, PrintCellValues values) {
        Objects.requireNonNull(values, "values");
        requireMargin(values.safeTopMm(), "safeTopMm");
        requireMargin(values.safeBottomMm(), "safeBottomMm");
        requireMargin(values.safeSideMm(), "safeSideMm");
        requireMargin(values.bleedMm(), "bleedMm");
        // (seam_mode IS NULL) = (seam_gap_mm IS NULL): on a cell a width never stands without its seam. An exception
        // may override the width alone.
        if (values.seamGapMm() != null && values.seamMode() == null) {
            throw PrintRules.invalidTogether("SeamNeedsGap", "A seam width needs its seam", "seamMode", "seamGapMm");
        }
        values.requireCompleteFor(shape, layout);
        return values;
    }

    private static void requireMargin(BigDecimal margin, String field) {
        if (margin == null) {
            throw PrintRules.invalid(field, "NotNull", "A matrix cell states its " + field + "; 0 means none");
        }
    }

    /** Whether this is the cell of {@code typeId} in {@code layout}: the key {@code uk_print_method_rules_cell}. */
    public boolean isAt(UUID typeId, PrintLayout layout) {
        return printProductTypeId.equals(typeId) && this.layout == layout;
    }

    public UUID id() { return id; }
    public UUID printProductTypeId() { return printProductTypeId; }
    public PrintShape shape() { return shape; }
    public PrintLayout layout() { return layout; }
    public PrintCellValues values() { return values; }
    public long version() { return version; }
}
