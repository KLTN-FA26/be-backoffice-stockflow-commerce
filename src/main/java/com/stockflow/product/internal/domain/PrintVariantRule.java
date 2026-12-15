package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRoot;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Objects;
import java.util.UUID;

/**
 * A catalogue variant's exception to the matrix ({@code product.print_variant_rules}): for one print method and layout,
 * switch the cell off ({@code allowed = false}), or switch it on or override its values ({@code allowed = true}, a
 * null value being the cell's). Always with a reason, since an exception is someone overruling the general rule.
 *
 * <p>Stated here a second time (CLAUDE.md §7): a cell switched off overrides nothing ({@code ck_print_variant_rules_off}),
 * the value ranges ({@link PrintCellValues}, {@code ck_print_variant_rules_values}) and the reason
 * ({@code ck_print_variant_rules_reason}). Its key (variant, method, layout) never changes - another key is another
 * exception. Whether a switched-on cell has the geometry of its shape is not decided here: the variant's type, and so
 * the shape, may change after the exception was written; the effective rule checks the merged values
 * ({@link PrintCellValues#geometryProblem}) and drops an incomplete one as {@code INCOMPLETE}.</p>
 */
public final class PrintVariantRule extends AggregateRoot {

    private final UUID id;
    private final UUID variantId;
    private final UUID printMethodId;
    private final PrintLayout layout;
    private boolean allowed;
    private PrintCellValues values;
    private String reason;
    private final long version;

    /** Rehydration from storage. New exceptions go through {@link #switchOff} or {@link #allow}. */
    public PrintVariantRule(UUID id, UUID variantId, UUID printMethodId, PrintLayout layout, boolean allowed,
                            PrintCellValues values, String reason, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.variantId = Objects.requireNonNull(variantId, "variantId");
        this.printMethodId = Objects.requireNonNull(printMethodId, "printMethodId");
        this.layout = Objects.requireNonNull(layout, "layout");
        apply(allowed, values, reason);
        this.version = version;
    }

    /** The variant may not print {@code layout} with the method, whatever the matrix says. */
    public static PrintVariantRule switchOff(UUID id, UUID variantId, UUID printMethodId, PrintLayout layout,
                                             String reason) {
        return new PrintVariantRule(id, variantId, printMethodId, layout, false, PrintCellValues.NONE, reason, 0L);
    }

    /** The variant may print {@code layout} with the method, with {@code values} over the cell's (if there is one). */
    public static PrintVariantRule allow(UUID id, UUID variantId, UUID printMethodId, PrintLayout layout,
                                         PrintCellValues values, String reason) {
        return new PrintVariantRule(id, variantId, printMethodId, layout, true, values, reason, 0L);
    }

    /** @param expectedVersion the version the caller's edit was based on */
    public void change(long expectedVersion, boolean allowed, PrintCellValues values, String reason) {
        requireVersion(expectedVersion);
        apply(allowed, values, reason);
    }

    public void requireVersion(long expectedVersion) {
        if (expectedVersion != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Print exception %s changed meanwhile (version %d, action based on %d)"
                            .formatted(id, version, expectedVersion));
        }
    }

    private void apply(boolean allowed, PrintCellValues values, String reason) {
        PrintCellValues checked = values == null ? PrintCellValues.NONE : values;
        if (!allowed && !checked.isEmpty()) {
            throw PrintRules.invalid("allowed", "OffOverridesNothing",
                    "A cell switched off for the variant cannot override its values");
        }
        this.reason = PrintRules.requireText(reason, "reason", 200);
        this.allowed = allowed;
        this.values = checked;
    }

    public UUID id() { return id; }
    public UUID variantId() { return variantId; }
    public UUID printMethodId() { return printMethodId; }
    public PrintLayout layout() { return layout; }
    public boolean allowed() { return allowed; }
    public PrintCellValues values() { return values; }
    public String reason() { return reason; }
    public long version() { return version; }
}
