package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRoot;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A print product type with the model materials it takes by itself ({@code product.print_product_types} and
 * {@code product.print_product_type_materials}): "PET plastic cup", a CUP, takes {@code pet-clear}. A template whose
 * model is of the type's shape and one of its materials belongs to it, unless its variant was put in a type by hand.
 *
 * <p>Stated here a second time (CLAUDE.md §7): code and shape never change ({@code tg_print_product_types_frozen} -
 * every cell declared for a cup is cup geometry), a material is a code of the model's ({@code ..._material}'s format,
 * and {@link PrintShape#materials} for which codes a shape has). One ACTIVE type per (shape, material)
 * ({@code uk_print_product_type_materials_active}) spans types: the service asks the repository before it saves, the
 * index is the net. Never deleted: {@link #deactivate}; an INACTIVE type gives no print option, even to a variant put
 * in it by hand.</p>
 */
public final class PrintProductType extends AggregateRoot {

    /** {@code ck_print_product_type_materials_material}. */
    private static final Pattern MATERIAL = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");

    private final UUID id;
    private final String code;
    private final PrintShape shape;
    private String name;
    private int sortOrder;
    private PrintConfigStatus status;
    private final long version;
    private final Set<String> materials;

    /** Rehydration from storage. New types go through {@link #create}. */
    public PrintProductType(UUID id, String code, PrintShape shape, String name, int sortOrder,
                            PrintConfigStatus status, long version, Collection<String> materials) {
        this.id = Objects.requireNonNull(id, "id");
        this.code = PrintRules.requireCode(code, "code");
        this.shape = Objects.requireNonNull(shape, "shape");
        this.name = PrintRules.requireText(name, "name", 100);
        this.sortOrder = sortOrder;
        this.status = Objects.requireNonNull(status, "status");
        this.version = version;
        this.materials = requireMaterials(shape, materials);
    }

    public static PrintProductType create(UUID id, String code, PrintShape shape, String name, int sortOrder,
                                          Collection<String> materials) {
        return new PrintProductType(id, code, shape, name, sortOrder, PrintConfigStatus.ACTIVE, 0L, materials);
    }

    /** @param expectedVersion the version the caller's edit was based on */
    public void update(long expectedVersion, String name, int sortOrder, Collection<String> materials) {
        requireVersion(expectedVersion);
        this.name = PrintRules.requireText(name, "name", 100);
        this.sortOrder = sortOrder;
        Set<String> checked = requireMaterials(shape, materials);
        this.materials.clear();
        this.materials.addAll(checked);
    }

    public void activate(long expectedVersion) {
        requireVersion(expectedVersion);
        status = PrintConfigStatus.ACTIVE;
    }

    public void deactivate(long expectedVersion) {
        requireVersion(expectedVersion);
        status = PrintConfigStatus.INACTIVE;
    }

    public void requireVersion(long expectedVersion) {
        if (expectedVersion != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Print product type %s changed meanwhile (version %d, action based on %d)"
                            .formatted(code, version, expectedVersion));
        }
    }

    /**
     * Whether a template model of {@code modelShape} and {@code material} joins this type by itself: the automatic
     * match, which an ACTIVE type alone takes part in.
     */
    public boolean matches(PrintShape modelShape, String material) {
        return isActive() && shape == modelShape && materials.contains(material);
    }

    private static Set<String> requireMaterials(PrintShape shape, Collection<String> materials) {
        Set<String> checked = new TreeSet<>();
        if (materials == null) {
            return checked;
        }
        int i = 0;
        for (String material : materials) {
            String field = "materials[" + i++ + "]";
            if (material == null || !MATERIAL.matcher(material).matches()) {
                throw PrintRules.invalid(field, "Pattern",
                        "A material is a model's code: lower-case letters and digits joined by hyphens");
            }
            if (!shape.materials().contains(material)) {
                throw PrintRules.invalid(field, "OneOf", "A %s model has no material %s; it has %s"
                        .formatted(shape, material, new TreeSet<>(shape.materials())));
            }
            if (!checked.add(material)) {
                throw PrintRules.invalid(field, "Duplicate", "Material " + material + " is listed twice");
            }
        }
        return checked;
    }

    public boolean isActive() {
        return status == PrintConfigStatus.ACTIVE;
    }

    public UUID id() { return id; }
    public String code() { return code; }
    public PrintShape shape() { return shape; }
    public String name() { return name; }
    public int sortOrder() { return sortOrder; }
    public PrintConfigStatus status() { return status; }
    public long version() { return version; }
    public Set<String> materials() { return Set.copyOf(materials); }
}
