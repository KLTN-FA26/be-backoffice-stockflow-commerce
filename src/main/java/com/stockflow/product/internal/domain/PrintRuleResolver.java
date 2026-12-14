package com.stockflow.product.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.product.api.PrintOption;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The effective print rule of a customization template - the one place it is computed (data design d, plan §3.2 "one
 * place computes the result"). Pure: the caller loads the facts in a fixed number of statements and asks for as many
 * templates as it likes.
 *
 * <p>The steps of data design d:</p>
 * <ol>
 *   <li>the template's variant, shape and material ({@link TemplatePrintFacts});</li>
 *   <li>its print product type: the variant's manual type if it has one - an INACTIVE or other-shape one gives none,
 *       the automatic match is then not tried - else the ACTIVE type taking the model's shape and material;</li>
 *   <li>every ACTIVE method in every layout;</li>
 *   <li>each value: the exception's, else the cell's, else the method's (the colour limit) or 0 (a margin);</li>
 *   <li>the exception decides whether the option is allowed; without one, the cell's existence does;</li>
 *   <li>a {@code BLACK_ONLY} template allows one colour and no white whatever the method (plan §10 V12);</li>
 *   <li>the merged geometry must be the template's shape's - a frame for a cup on one or two sides, a seam for a cup all
 *       round, neither for a bag; else the option is dropped and reported {@link Incomplete};</li>
 *   <li>the frames must fit the template's own band ({@link Problem#BAND}), which the database cannot check: it
 *       depends on each model's measures;</li>
 *   <li>the result is a {@link PrintOption} with its sources and {@link PrintRuleFingerprint fingerprint};</li>
 *   <li>no type and no exception switching an option on: no option.</li>
 * </ol>
 *
 * <p>A stored row that breaks a rule the aggregates enforce cannot reach here - rehydration refuses it - but an
 * exception's values merged over a cell can still combine into an impossible one (a {@code GAP} seam inherited with an
 * overridden 0 mm width): that option is reported incomplete too, so one bad row never breaks every reader.</p>
 */
public final class PrintRuleResolver {

    /** How the template's print product type was found. */
    public enum TypeSource {
        /** The variant was put in the type by hand ({@code print_variant_types}). */
        MANUAL,
        /** The model's shape and material matched an ACTIVE type. */
        AUTOMATIC
    }

    /** Why a template has no print product type (step 9). */
    public enum TypeProblem {
        /** The template has no model, or a model of no print shape. */
        NO_MODEL,
        /** The variant's manual type is INACTIVE: it gives no option, and the automatic match is not tried. */
        MANUAL_TYPE_INACTIVE,
        /** The variant's manual type is of the other shape (the database refuses it; read defensively). */
        MANUAL_TYPE_OTHER_SHAPE,
        /** No ACTIVE type takes the model's shape and material. */
        NO_ACTIVE_TYPE
    }

    /** Why an allowed method and layout is not offered. */
    public enum Problem {
        /** The template has no model of a print shape. */
        NO_MODEL,
        /** The exception's values merged over the cell's combine into an impossible rule. */
        VALUES,
        /** The merged geometry is not the shape's: a frame for a cup on one or two sides, a seam all round. */
        GEOMETRY,
        /**
         * The frames do not fit this template's printable band ({@link PrintCellValues#bandProblem}): wider than its
         * circumference (half of it, on two sides) or taller than it. A cell is shared by every model of its type, so
         * a frame right for one cup can be wrong for a smaller one; only the template's own model can tell.
         */
        BAND
    }

    /** An allowed method and layout dropped because its merged rule cannot be printed on the template. */
    public record Incomplete(UUID printMethodId, String methodCode, PrintLayout layout, String field, String reason,
                             Problem problem) {
    }

    /**
     * The effective rule of one template.
     *
     * @param type        the print product type, or null with {@code typeProblem} saying why
     * @param typeSource  how the type was found, or null when there is none
     * @param manualType  the variant's manual type even when it gives nothing (INACTIVE), or null
     */
    public record Resolution(TemplatePrintFacts template, PrintProductType type, TypeSource typeSource,
                             TypeProblem typeProblem, PrintProductType manualType, List<PrintOption> options,
                             List<Incomplete> incomplete) {

        public Resolution {
            options = List.copyOf(options);
            incomplete = List.copyOf(incomplete);
        }
    }

    private static final Comparator<PrintMethod> METHOD_ORDER =
            Comparator.comparingInt((PrintMethod m) -> m.spec().sortOrder()).thenComparing(PrintMethod::code);

    private final List<PrintMethod> activeMethods;
    private final Map<UUID, PrintProductType> typesById;
    private final List<PrintProductType> activeTypes;

    /**
     * @param methods every method (the INACTIVE ones are skipped)
     * @param types   every print product type
     */
    public PrintRuleResolver(Collection<PrintMethod> methods, Collection<PrintProductType> types) {
        this.activeMethods = methods.stream().filter(PrintMethod::isActive).sorted(METHOD_ORDER).toList();
        this.typesById = types.stream().collect(Collectors.toMap(PrintProductType::id, Function.identity()));
        this.activeTypes = types.stream().filter(PrintProductType::isActive)
                .sorted(Comparator.comparingInt(PrintProductType::sortOrder).thenComparing(PrintProductType::code))
                .toList();
    }

    /**
     * @param manualTypeId the variant's manual type, or null for the automatic match
     * @param exceptions   the variant's exceptions (others are ignored)
     */
    public Resolution resolve(TemplatePrintFacts template, UUID manualTypeId, Collection<PrintVariantRule> exceptions) {
        PrintProductType manual = manualTypeId == null ? null : typesById.get(manualTypeId);
        PrintProductType type = null;
        TypeSource source = null;
        TypeProblem problem = null;
        if (template.shape() == null) {
            problem = TypeProblem.NO_MODEL;
        } else if (manual != null) {
            if (!manual.isActive()) {
                problem = TypeProblem.MANUAL_TYPE_INACTIVE;
            } else if (manual.shape() != template.shape()) {
                problem = TypeProblem.MANUAL_TYPE_OTHER_SHAPE;
            } else {
                type = manual;
                source = TypeSource.MANUAL;
            }
        } else {
            type = activeTypes.stream().filter(t -> t.matches(template.shape(), template.material())).findFirst()
                    .orElse(null);
            source = type == null ? null : TypeSource.AUTOMATIC;
            problem = type == null ? TypeProblem.NO_ACTIVE_TYPE : null;
        }
        List<PrintVariantRule> own = exceptions.stream()
                .filter(x -> x.variantId().equals(template.variantId())).toList();
        List<PrintOption> options = new ArrayList<>();
        List<Incomplete> incomplete = new ArrayList<>();
        for (PrintMethod method : activeMethods) {
            for (PrintLayout layout : PrintLayout.values()) {
                Optional<PrintMethodRule> cell = type == null ? Optional.empty() : method.cell(type.id(), layout);
                PrintVariantRule exception = own.stream()
                        .filter(x -> x.printMethodId().equals(method.id()) && x.layout() == layout)
                        .findFirst().orElse(null);
                boolean allowed = exception != null ? exception.allowed() : cell.isPresent();
                if (!allowed) {
                    continue;
                }
                PrintMethodRule found = cell.orElse(null);
                if (template.shape() == null) {
                    incomplete.add(new Incomplete(method.id(), method.code(), layout, "template",
                            "The template has no model of a print shape", Problem.NO_MODEL));
                    continue;
                }
                PrintCellValues merged;
                try {
                    PrintCellValues base = found == null ? PrintCellValues.NONE : found.values();
                    merged = exception == null ? base : base.overriddenBy(exception.values());
                } catch (BusinessException impossible) {
                    incomplete.add(new Incomplete(method.id(), method.code(), layout,
                            impossible.fieldErrors().isEmpty() ? "values" : impossible.fieldErrors().get(0).field(),
                            impossible.getMessage(), Problem.VALUES));
                    continue;
                }
                var geometry = merged.geometryError(template.shape(), layout);
                if (geometry.isPresent()) {
                    incomplete.add(new Incomplete(method.id(), method.code(), layout, geometry.get().field(),
                            geometry.get().message(), Problem.GEOMETRY));
                    continue;
                }
                TemplatePrintFacts.Band band = template.band();
                var unfit = band == null ? Optional.<com.stockflow.common.api.FieldError>empty()
                        : merged.bandError(layout, band.circumferenceMm(), band.heightMm());
                if (unfit.isPresent()) {
                    incomplete.add(new Incomplete(method.id(), method.code(), layout, unfit.get().field(),
                            unfit.get().message(), Problem.BAND));
                    continue;
                }
                options.add(option(template, type, method, layout, found, exception, merged));
            }
        }
        return new Resolution(template, type, source, problem, manual, options, incomplete);
    }

    private static PrintOption option(TemplatePrintFacts template, PrintProductType type, PrintMethod method,
                                      PrintLayout layout, PrintMethodRule cell, PrintVariantRule exception,
                                      PrintCellValues merged) {
        PrintCellValues fromException = exception == null ? PrintCellValues.NONE : exception.values();
        PrintCellValues fromCell = cell == null ? PrintCellValues.NONE : cell.values();
        PrintMethodSpec spec = method.spec();
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("allowed", (exception != null ? PrintRuleSource.EXCEPTION : PrintRuleSource.MATRIX).name());

        int maxColours;
        if (fromException.maxColours() != null) {
            maxColours = fromException.maxColours();
            sources.put("maxColours", PrintRuleSource.EXCEPTION.name());
        } else if (fromCell.maxColours() != null) {
            maxColours = fromCell.maxColours();
            sources.put("maxColours", PrintRuleSource.MATRIX.name());
        } else {
            maxColours = spec.maxColours();
            sources.put("maxColours", PrintRuleSource.METHOD.name());
        }
        boolean whiteInk = spec.whiteInk();
        boolean whiteCounts = spec.whiteCounts();
        boolean whiteUnderbase = spec.whiteUnderbase();
        String whiteSource = PrintRuleSource.METHOD.name();
        if (template.blackOnly()) {
            maxColours = 1;
            whiteInk = false;
            whiteCounts = false;
            whiteUnderbase = false;
            sources.put("maxColours", PrintRuleSource.TEMPLATE.name());
            whiteSource = PrintRuleSource.TEMPLATE.name();
        }
        for (String field : List.of("whiteInk", "whiteCounts", "whiteUnderbase")) {
            sources.put(field, whiteSource);
        }
        for (String field : List.of("inkMode", "toneMode", "minLineMm", "minTextPt", "minReverseLineMm",
                "minReverseTextPt", "specialInks", "overLimitPolicy", "taperedCupArtwork")) {
            sources.put(field, PrintRuleSource.METHOD.name());
        }
        source(sources, "frameWidthMm", fromException.frameWidthMm(), fromCell.frameWidthMm());
        source(sources, "frameHeightMm", fromException.frameHeightMm(), fromCell.frameHeightMm());
        source(sources, "seamMode", fromException.seamMode(), fromCell.seamMode());
        source(sources, "seamGapMm", fromException.seamGapMm(), fromCell.seamGapMm());
        source(sources, "safeTopMm", fromException.safeTopMm(), fromCell.safeTopMm());
        source(sources, "safeBottomMm", fromException.safeBottomMm(), fromCell.safeBottomMm());
        source(sources, "safeSideMm", fromException.safeSideMm(), fromCell.safeSideMm());
        source(sources, "bleedMm", fromException.bleedMm(), fromCell.bleedMm());

        PrintOption unsigned = new PrintOption(template.templateId(), method.id(), method.code(), spec.name(),
                spec.customerNote(), layout.name(), spec.inkMode().name(), maxColours, whiteInk, whiteCounts,
                whiteUnderbase, spec.toneMode().name(), spec.minLineMm(), spec.minTextPt(), spec.minReverseLineMm(),
                spec.minReverseTextPt(), spec.specialInks(), spec.overLimitPolicy().name(),
                spec.taperedCupArtwork().name(), merged.frameWidthMm(), merged.frameHeightMm(),
                merged.seamMode() == null ? null : merged.seamMode().name(), merged.seamGapMm(),
                orZero(merged.safeTopMm()), orZero(merged.safeBottomMm()), orZero(merged.safeSideMm()),
                orZero(merged.bleedMm()), type == null ? null : type.id(), type == null ? null : type.code(),
                type == null ? null : type.name(), sources, null, spec.minOrderQuantity(), spec.leadTimeDays());
        return withFingerprint(unsigned);
    }

    /** {@code option} with its {@link PrintRuleFingerprint}. */
    static PrintOption withFingerprint(PrintOption o) {
        return new PrintOption(o.templateId(), o.printMethodId(), o.methodCode(), o.methodName(), o.customerNote(),
                o.printLayout(), o.inkMode(), o.maxColours(), o.whiteInk(), o.whiteCounts(), o.whiteUnderbase(),
                o.toneMode(), o.minLineMm(), o.minTextPt(), o.minReverseLineMm(), o.minReverseTextPt(),
                o.specialInks(), o.overLimitPolicy(), o.taperedCupArtwork(), o.frameWidthMm(), o.frameHeightMm(),
                o.seamMode(), o.seamGapMm(), o.safeTopMm(), o.safeBottomMm(), o.safeSideMm(), o.bleedMm(),
                o.printProductTypeId(), o.productTypeCode(), o.productTypeName(), o.sources(),
                PrintRuleFingerprint.of(o), o.minOrderQuantity(), o.leadTimeDays());
    }

    private static void source(Map<String, String> sources, String field, Object fromException, Object fromCell) {
        if (fromException != null) {
            sources.put(field, PrintRuleSource.EXCEPTION.name());
        } else if (fromCell != null) {
            sources.put(field, PrintRuleSource.MATRIX.name());
        }
    }

    private static BigDecimal orZero(BigDecimal value) {
        return Objects.requireNonNullElse(value, BigDecimal.ZERO.setScale(2));
    }
}
