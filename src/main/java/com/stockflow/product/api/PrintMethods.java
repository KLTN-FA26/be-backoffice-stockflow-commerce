package com.stockflow.product.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The print rules in force, as other modules read them (design-3d-print plan §3.2 "one place computes the result",
 * §10 V1, V2): what a customer may print on a customization template, by which method and in which layout. Computed in
 * one place in the product module from the variant's exceptions, the matrix cell of the template's print product type
 * and the method itself; read-only.
 *
 * <p>The input is a template, never a variant: a variant has several templates over time and a draft keeps its own
 * (V2). An option's {@link PrintOption#fingerprint} is what a design's exported files are compared against: equal
 * fingerprints, the same printable rule.</p>
 */
public interface PrintMethods {

    /**
     * The options of one template, by method display order then layout ({@code ONE_SIDE}, {@code TWO_SIDES},
     * {@code FULL_WRAP}). Only ACTIVE methods; an option whose merged geometry is incomplete for the template's shape
     * is left out. Empty for an unknown template, one with no model, or one of no ACTIVE print product type and no
     * exception switching an option on.
     */
    List<PrintOption> optionsOf(UUID templateId);

    /**
     * {@link #optionsOf(UUID)} for several templates in one batch of reads (a fixed number of statements, whatever the
     * count). Every template asked for is a key, an unknown one with an empty list.
     */
    Map<UUID, List<PrintOption>> optionsOf(Collection<UUID> templateIds);

    /** The option of {@code methodCode} in {@code printLayout} on a template, with its fingerprint; empty if not offered. */
    Optional<PrintOption> option(UUID templateId, String methodCode, String printLayout);

    /** A print method by its code, ACTIVE or not. */
    Optional<PrintMethodSummary> methodByCode(String code);

    /** Every print method, ACTIVE or not, in display order, in one read. */
    List<PrintMethodSummary> all();

    /**
     * The print methods of {@code ids}, ACTIVE or not, by id, in one read: a warehouse names the methods it prints by
     * id (task 3.5). An unknown id is absent; empty in, empty out.
     */
    Map<UUID, PrintMethodSummary> methodsById(Collection<UUID> ids);
}
