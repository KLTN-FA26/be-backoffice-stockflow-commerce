package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRoot;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Collection;
import java.util.Objects;
import java.util.UUID;

/**
 * A catalogue variant put in a print product type by hand ({@code product.print_variant_types}; plan §10 V3). The row
 * is the manual choice; "automatic" is its absence, never a null, so a request that leaves the field out cannot erase
 * a choice by accident. On the variant rather than its template, so a new template of the variant keeps it.
 *
 * <p>Stated here a second time (CLAUDE.md §7): the type's shape is the shape of every model the variant's templates
 * have ({@code tg_print_variant_types_shape}, {@code tg_customization_templates_print_shape}). That spans three tables,
 * so the service hands {@link #requireShapeOf} the variant's model shapes; the trigger is the net under the variant's
 * lock.</p>
 */
public final class PrintVariantType extends AggregateRoot {

    private final UUID id;
    private final UUID variantId;
    private UUID printProductTypeId;
    private final long version;

    /** Rehydration from storage. A new choice goes through {@link #choose}. */
    public PrintVariantType(UUID id, UUID variantId, UUID printProductTypeId, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.variantId = Objects.requireNonNull(variantId, "variantId");
        this.printProductTypeId = Objects.requireNonNull(printProductTypeId, "printProductTypeId");
        this.version = version;
    }

    /**
     * @param type        the type chosen
     * @param modelShapes the shapes of the variant's templates' models (from {@link PrintShape#ofKind})
     */
    public static PrintVariantType choose(UUID id, UUID variantId, PrintProductType type,
                                          Collection<PrintShape> modelShapes) {
        requireShapeOf(type, modelShapes);
        return new PrintVariantType(id, variantId, type.id(), 0L);
    }

    /** The variant moves to another type, under the same rule as {@link #choose}. */
    public void moveTo(long expectedVersion, PrintProductType type, Collection<PrintShape> modelShapes) {
        if (expectedVersion != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Variant %s's print product type changed meanwhile (version %d, action based on %d)"
                            .formatted(variantId, version, expectedVersion));
        }
        requireShapeOf(type, modelShapes);
        this.printProductTypeId = type.id();
    }

    /** Refuses a type whose shape a template model of the variant contradicts. */
    public static void requireShapeOf(PrintProductType type, Collection<PrintShape> modelShapes) {
        for (PrintShape shape : modelShapes) {
            if (shape != type.shape()) {
                throw PrintRules.invalid("printProductTypeId", "Shape",
                        "Print product type %s is for a %s, and a template of this variant is a %s"
                                .formatted(type.code(), type.shape(), shape));
            }
        }
    }

    public UUID id() { return id; }
    public UUID variantId() { return variantId; }
    public UUID printProductTypeId() { return printProductTypeId; }
    public long version() { return version; }
}
