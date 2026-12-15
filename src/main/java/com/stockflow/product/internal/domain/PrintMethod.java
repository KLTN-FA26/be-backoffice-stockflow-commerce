package com.stockflow.product.internal.domain;

import com.stockflow.common.domain.AggregateRoot;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A print method with its matrix cells ({@code product.print_methods} and {@code product.print_method_rules}): the
 * lowest tier of the print rules, and the product types it prints on. One aggregate because a cell is the method's
 * (deleted with it, saved with it in one admin "Save") and its colour limit falls back to the method's.
 *
 * <p>Stated here a second time (CLAUDE.md §7): the code's format and that it never changes
 * ({@code ck_print_methods_code}, {@code tg_print_methods_code_frozen} - a layout document, a frozen snapshot and
 * design's foreign key name the method by it), what {@link PrintMethodSpec} checks, and one cell per (type, layout)
 * ({@code uk_print_method_rules_cell}). Never deleted: {@link #deactivate} keeps what designs and history name.
 * Whether a name is another method's ({@code uk_print_methods_name}) is the service's question.</p>
 */
public final class PrintMethod extends AggregateRoot {

    private static final Comparator<PrintMethodRule> CELL_ORDER =
            Comparator.comparing(PrintMethodRule::printProductTypeId).thenComparing(PrintMethodRule::layout);

    private final UUID id;
    private final String code;
    private PrintMethodSpec spec;
    private PrintConfigStatus status;
    private final long version;
    private final List<PrintMethodRule> cells;

    /** Rehydration from storage. New methods go through {@link #create}. */
    public PrintMethod(UUID id, String code, PrintMethodSpec spec, PrintConfigStatus status, long version,
                       List<PrintMethodRule> cells) {
        this.id = Objects.requireNonNull(id, "id");
        this.code = PrintRules.requireCode(code, "code");
        this.spec = Objects.requireNonNull(spec, "spec");
        this.status = Objects.requireNonNull(status, "status");
        this.version = version;
        this.cells = new ArrayList<>();
        cells.forEach(this::addCell);
    }

    public static PrintMethod create(UUID id, String code, PrintMethodSpec spec) {
        return new PrintMethod(id, code, spec, PrintConfigStatus.ACTIVE, 0L, List.of());
    }

    /** @param expectedVersion the version the caller's edit was based on */
    public void update(long expectedVersion, PrintMethodSpec spec) {
        requireVersion(expectedVersion);
        this.spec = Objects.requireNonNull(spec, "spec");
    }

    public void activate(long expectedVersion) {
        requireVersion(expectedVersion);
        status = PrintConfigStatus.ACTIVE;
    }

    /** Switched off, never removed: the designs and the history that name it keep it. */
    public void deactivate(long expectedVersion) {
        requireVersion(expectedVersion);
        status = PrintConfigStatus.INACTIVE;
    }

    /** Refuses an action based on an older read. */
    public void requireVersion(long expectedVersion) {
        if (expectedVersion != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Print method %s changed meanwhile (version %d, action based on %d)"
                            .formatted(code, version, expectedVersion));
        }
    }

    /**
     * The method prints on {@code typeId} (of {@code shape}) in {@code layout} with {@code values}: a new cell, or new
     * values for the one already there, which keeps its id (the history and the unique key follow one row).
     *
     * @param newCellId    the id a new cell gets; unused when the cell exists
     * @param cellVersion  the version of the existing cell the caller's edit was based on; unused for a new cell
     * @return the cell as it now is
     */
    public PrintMethodRule putCell(UUID newCellId, UUID typeId, PrintShape shape, PrintLayout layout,
                                   PrintCellValues values, long cellVersion) {
        Optional<PrintMethodRule> existing = cell(typeId, layout);
        if (existing.isPresent()) {
            PrintMethodRule cell = existing.get();
            if (cell.shape() != shape) {
                throw PrintRules.invalid("printProductTypeId", "Shape",
                        "Print product type %s is a %s, not a %s".formatted(typeId, cell.shape(), shape));
            }
            cell.change(cellVersion, values);
            return cell;
        }
        PrintMethodRule cell = new PrintMethodRule(newCellId, typeId, shape, layout, values, 0L);
        addCell(cell);
        return cell;
    }

    /** No row is "not allowed": removing the cell switches the combination off. */
    public PrintMethodRule removeCell(UUID typeId, PrintLayout layout) {
        PrintMethodRule cell = cell(typeId, layout).orElseThrow(() -> PrintRules.invalid("printLayout", "NotFound",
                "Print method %s has no cell for type %s in %s".formatted(code, typeId, layout)));
        cells.remove(cell);
        return cell;
    }

    public Optional<PrintMethodRule> cell(UUID typeId, PrintLayout layout) {
        return cells.stream().filter(c -> c.isAt(typeId, layout)).findFirst();
    }

    private void addCell(PrintMethodRule cell) {
        if (cell(cell.printProductTypeId(), cell.layout()).isPresent()) {
            throw PrintRules.invalid("printLayout", "Duplicate", "Print method %s already has a cell for type %s in %s"
                    .formatted(code, cell.printProductTypeId(), cell.layout()));
        }
        cells.add(cell);
        cells.sort(CELL_ORDER);
    }

    /** The colour limit of a cell: its own, else the method's. */
    public int maxColoursOf(PrintMethodRule cell) {
        return cell.values().maxColours() != null ? cell.values().maxColours() : spec.maxColours();
    }

    public boolean isActive() {
        return status == PrintConfigStatus.ACTIVE;
    }

    public UUID id() { return id; }
    public String code() { return code; }
    public PrintMethodSpec spec() { return spec; }
    public PrintConfigStatus status() { return status; }
    public long version() { return version; }
    public List<PrintMethodRule> cells() { return List.copyOf(cells); }
}
