package com.stockflow.product.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The print product types, as other modules read them (ADR-0021; KE-HOACH 3.3): which type a catalogue variant (quy
 * cách) belongs to, so the order module can take the markup pair of layer (b) of its margin policy for a customer's SKU
 * drawn on it. Read-only; computed by the same rule the print options are ({@code PrintRuleResolver}).
 */
public interface PrintProductTypes {

    /** Every print product type, ACTIVE or not, by display order then code. */
    List<PrintProductTypeSummary> all();

    /** One print product type by id, ACTIVE or not. */
    Optional<PrintProductTypeSummary> find(UUID id);

    /**
     * The print product type of each of {@code variantIds}, in a fixed number of statements whatever their count: the
     * variant's manual type ({@code print_variant_types}) when it has one - even an INACTIVE one, which the caller then
     * skips, as the print options do, rather than falling back to the automatic match - else the ACTIVE type matching
     * the shape and material of the model of the variant's active customization template. A variant of neither is
     * absent; empty in, empty out.
     */
    Map<UUID, PrintProductTypeSummary> ofVariants(Collection<UUID> variantIds);
}
