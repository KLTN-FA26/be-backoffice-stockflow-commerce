package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRoot;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A material a 3D model's print meshes are made of ({@code product.print_materials}): the code the file names
 * ({@code stock:<code>}), what the admin and the customer read, the shape it is for and its {@link PrintMaterialTone}.
 * Data, not code (product owner, 2026-12-20): a new material is a new row. A code is one shape's: {@code kraft-white}
 * is a bag's paper and, in a row of its own, a box's board ({@code uk_print_materials_code_shape}).
 *
 * <p>Stated here a second time (CLAUDE.md §7): code and shape never change ({@code tg_print_materials_frozen} - model
 * files and print product types name the code); never deleted, {@link #deactivate}: an INACTIVE material is refused
 * on a new model, what already uses it keeps working.</p>
 */
public final class PrintMaterial extends AggregateRoot {

    /** {@code ck_print_materials_code}: what follows {@code stock:} in a model file. */
    public static final Pattern CODE = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
    private static final int CODE_MAX = 32;
    private static final int NAME_MAX = 100;
    public static final int NOTE_MAX = 300;

    private final UUID id;
    private final String code;
    private final PrintShape shape;
    private String name;
    private PrintMaterialTone tone;
    private String customerNote;
    private int sortOrder;
    private PrintConfigStatus status;
    private final long version;

    /** Rehydration from storage. New materials go through {@link #create}. */
    public PrintMaterial(UUID id, String code, PrintShape shape, String name, PrintMaterialTone tone, String customerNote,
                         int sortOrder, PrintConfigStatus status, long version) {
        this.id = Objects.requireNonNull(id, "id");
        this.code = requireCode(code);
        this.shape = Objects.requireNonNull(shape, "shape");
        this.name = PrintRules.requireText(name, "name", NAME_MAX);
        this.tone = Objects.requireNonNull(tone, "tone");
        this.customerNote = PrintRules.optionalText(customerNote, "customerNote", NOTE_MAX);
        this.sortOrder = sortOrder;
        this.status = Objects.requireNonNull(status, "status");
        this.version = version;
    }

    public static PrintMaterial create(UUID id, String code, PrintShape shape, String name, PrintMaterialTone tone,
                                       String customerNote, int sortOrder) {
        if (shape == null) {
            throw PrintRules.invalid("shape", "NotNull", "Choose the shape: CUP, BAG or BOX");
        }
        if (tone == null) {
            throw PrintRules.invalid("tone", "NotNull", "Choose the base: WHITE, DARK or OTHER");
        }
        return new PrintMaterial(id, code, shape, name, tone, customerNote, sortOrder, PrintConfigStatus.ACTIVE, 0L);
    }

    /** @param expectedVersion the version the caller's edit was based on */
    public void update(long expectedVersion, String name, PrintMaterialTone tone, String customerNote, int sortOrder) {
        requireVersion(expectedVersion);
        this.name = PrintRules.requireText(name, "name", NAME_MAX);
        this.tone = Objects.requireNonNull(tone, "tone");
        this.customerNote = PrintRules.optionalText(customerNote, "customerNote", NOTE_MAX);
        this.sortOrder = sortOrder;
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
                    "Print material %s changed meanwhile (version %d, action based on %d)"
                            .formatted(code, version, expectedVersion));
        }
    }

    /** {@code ck_print_materials_code}, as {@link PrintProductType} checks a material it takes. */
    public static String requireCode(String code) {
        if (code == null || code.length() > CODE_MAX || !CODE.matcher(code).matches()) {
            throw PrintRules.invalid("code", "Pattern",
                    "A material code is lower-case letters and digits joined by hyphens, at most " + CODE_MAX
                            + " characters (the model names it stock:<code>)");
        }
        return code;
    }

    public boolean isActive() {
        return status == PrintConfigStatus.ACTIVE;
    }

    public UUID id() { return id; }
    public String code() { return code; }
    public PrintShape shape() { return shape; }
    public String name() { return name; }
    public PrintMaterialTone tone() { return tone; }
    public String customerNote() { return customerNote; }
    public int sortOrder() { return sortOrder; }
    public PrintConfigStatus status() { return status; }
    public long version() { return version; }
}
