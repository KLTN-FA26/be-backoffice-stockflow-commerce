package com.stockflow.product.internal.domain;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The print product type of a catalogue variant (ADR-0021; KE-HOACH 3.3), for the margin policy of the order module.
 * Pure. The type of a variant is the type of its active template as {@link PrintRuleResolver} finds it - the manual
 * type first, else the automatic match - with one difference the policy needs: where the resolver gives no type because
 * the variant's manual type is INACTIVE or of the other shape, this answers that manual type anyway, so the caller
 * sees the variant has a type whose pair does not apply and does not mistake it for a variant matched to another type.
 * A variant with no active template has only its manual type, if any.
 */
public final class VariantPrintTypes {

    private final PrintRuleResolver resolver;
    private final Map<UUID, PrintProductType> typesById;

    /** @param types every print product type */
    public VariantPrintTypes(Collection<PrintProductType> types) {
        this.resolver = new PrintRuleResolver(List.of(), types);
        this.typesById = types.stream().collect(Collectors.toMap(PrintProductType::id, Function.identity()));
    }

    /**
     * @param activeTemplate the facts of the variant's active template, or null when it has none
     * @param manualTypeId   the variant's manual type, or null
     */
    public Optional<PrintProductType> typeOf(TemplatePrintFacts activeTemplate, UUID manualTypeId) {
        PrintProductType manual = manualTypeId == null ? null : typesById.get(manualTypeId);
        if (activeTemplate == null) {
            return Optional.ofNullable(manual);
        }
        PrintRuleResolver.Resolution resolution = resolver.resolve(activeTemplate, manualTypeId, List.of());
        return Optional.ofNullable(resolution.type() != null ? resolution.type() : resolution.manualType());
    }
}
