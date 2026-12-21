package com.stockflow.order.internal.domain;

import com.stockflow.design.api.DesignPrint;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * What changed in print between a design and the one it revises (ADR-0021; KE-HOACH 3.11.4b, BR-Q31): the block
 * "compared with the previous version" puts the two side by side and marks these. Descriptive only - the system never
 * decides from it whether plates can be reused or what a print costs; people do (BR-Q01).
 *
 * <p>Inks are compared as a set of what is printed - colour, reference, and whether white, spot or special - so a
 * customer renaming an ink or listing the same inks in another order is no change, while a new shade is.</p>
 */
public final class PrintComparison {

    /** A print fact that differs: the method, the layout, the colours, the plates, the inks. */
    public enum Difference { METHOD, LAYOUT, COLOUR_COUNT, PLATE_COUNT, INKS }

    private PrintComparison() {
    }

    /**
     * The facts that differ between {@code parent} and {@code current}, in the order of {@link Difference}. Nothing to
     * compare (either side unknown) is no difference: the block is then not shown at all.
     */
    public static List<Difference> differences(DesignPrint parent, DesignPrint current) {
        if (parent == null || current == null) {
            return List.of();
        }
        List<Difference> found = new ArrayList<>();
        if (!same(parent.methodCode(), current.methodCode())) {
            found.add(Difference.METHOD);
        }
        if (!same(parent.layout(), current.layout())) {
            found.add(Difference.LAYOUT);
        }
        if (parent.colourCount() != current.colourCount()) {
            found.add(Difference.COLOUR_COUNT);
        }
        if (parent.plateCount() != current.plateCount()) {
            found.add(Difference.PLATE_COUNT);
        }
        if (!printed(parent.inks()).equals(printed(current.inks()))) {
            found.add(Difference.INKS);
        }
        return List.copyOf(found);
    }

    private static boolean same(String a, String b) {
        return Objects.equals(a == null ? null : a.strip().toUpperCase(Locale.ROOT),
                b == null ? null : b.strip().toUpperCase(Locale.ROOT));
    }

    /** The inks as what is printed, sorted: the customer's name for an ink is not part of it. */
    private static List<String> printed(List<DesignPrint.Ink> inks) {
        return inks.stream()
                .map(i -> String.join("|", i.hex() == null ? "" : i.hex().strip().toUpperCase(Locale.ROOT),
                        i.ref() == null ? "" : i.ref().strip().toUpperCase(Locale.ROOT),
                        String.valueOf(i.white()), String.valueOf(i.spot()), String.valueOf(i.special())))
                .sorted(Comparator.naturalOrder())
                .toList();
    }
}
