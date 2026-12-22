package com.stockflow.product.internal.controller;

import com.stockflow.product.internal.controller.dto.EffectivePrintRulesResponse;
import com.stockflow.product.internal.controller.dto.PrintCellRequest;
import com.stockflow.product.internal.controller.dto.PrintMethodRequest;
import com.stockflow.product.internal.controller.dto.PrintMethodResponse;
import com.stockflow.product.internal.controller.dto.PrintMaterialResponse;
import com.stockflow.product.internal.controller.dto.PrintProductTypeResponse;
import com.stockflow.product.internal.controller.dto.PrintRuleChangeResponse;
import com.stockflow.product.internal.controller.dto.PrintTypeMemberResponse;
import com.stockflow.product.internal.controller.dto.PrintVariantRuleRequest;
import com.stockflow.product.internal.controller.dto.PrintVariantRuleResponse;
import com.stockflow.product.internal.controller.dto.PrintVariantTypeResponse;
import com.stockflow.product.internal.controller.dto.UnmatchedPrintTemplateResponse;
import com.stockflow.product.internal.domain.OverLimitPolicy;
import com.stockflow.product.internal.domain.PlateReuse;
import com.stockflow.product.internal.domain.PrintCellValues;
import com.stockflow.product.internal.domain.PrintInkMode;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodSpec;
import com.stockflow.product.internal.domain.PrintMaterial;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintRuleResolver;
import com.stockflow.product.internal.domain.PrintRules;
import com.stockflow.product.internal.domain.PrintToneMode;
import com.stockflow.product.internal.domain.PrintVariantRule;
import com.stockflow.product.internal.domain.SeamMode;
import com.stockflow.product.internal.domain.TaperedCupArtwork;
import com.stockflow.product.internal.service.PrintMethodService;
import com.stockflow.product.internal.service.PrintOptionService;
import com.stockflow.product.internal.service.PrintMaterialService;
import com.stockflow.product.internal.service.PrintProductTypeService;
import com.stockflow.product.internal.service.PrintRuleChangeService;
import com.stockflow.product.internal.service.PrintVariantRuleService;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * The print configuration's requests and responses. An enum arrives as text and an unknown value is refused as
 * {@code PRINT_RULE_INVALID} on its field, like every other rule of the form, rather than as an unreadable body.
 */
@Component
class PrintRuleWebMapper {

    PrintMethodService.Edit toEdit(PrintMethodRequest r) {
        List<PrintMethodService.Cell> cells = null;
        if (r.cells() != null) {
            cells = new java.util.ArrayList<>();
            for (int i = 0; i < r.cells().size(); i++) {
                cells.add(toCell(r.cells().get(i), "cells[" + i + "]."));
            }
        }
        return new PrintMethodService.Edit(r.name(), parse(PrintInkMode.class, r.inkMode(), "inkMode"),
                r.maxColours(), r.whiteInk(), r.whiteCounts(), r.whiteUnderbase(),
                parse(PrintToneMode.class, r.toneMode(), "toneMode"), r.minLineMm(), r.minTextPt(),
                r.minReverseLineMm(), r.minReverseTextPt(), r.specialInks(),
                parse(OverLimitPolicy.class, r.overLimitPolicy(), "overLimitPolicy"),
                parse(TaperedCupArtwork.class, r.taperedCupArtwork(), "taperedCupArtwork"), r.customerNote(),
                r.sortOrder(), cells, r.minOrderQuantity(), r.leadTimeDays(),
                parse(PlateReuse.class, r.plateReuse(), "plateReuse"), r.plateIdleMonths(), r.plateLifeUnits());
    }

    private static PrintMethodService.Cell toCell(PrintCellRequest c, String at) {
        if (c == null) {
            throw PrintRules.invalid(at + "printLayout", "NotNull", "A cell is required");
        }
        return new PrintMethodService.Cell(c.printProductTypeId(),
                parse(PrintLayout.class, c.printLayout(), at + "printLayout"), c.maxColours(), c.frameWidthMm(),
                c.frameHeightMm(), parse(SeamMode.class, c.seamMode(), at + "seamMode"), c.seamGapMm(),
                c.safeTopMm(), c.safeBottomMm(), c.safeSideMm(), c.bleedMm());
    }

    PrintCellValues toValues(PrintVariantRuleRequest r) {
        return new PrintCellValues(r.maxColours(), r.frameWidthMm(), r.frameHeightMm(),
                parse(SeamMode.class, r.seamMode(), "seamMode"), r.seamGapMm(), r.safeTopMm(), r.safeBottomMm(),
                r.safeSideMm(), r.bleedMm());
    }

    /** {@code text} as a constant of {@code type}; null stays null (the caller decides what absent means). */
    static <E extends Enum<E>> E parse(Class<E> type, String text, String field) {
        if (text == null) {
            return null;
        }
        try {
            return Enum.valueOf(type, text.strip());
        } catch (IllegalArgumentException unknown) {
            throw PrintRules.invalid(field, "OneOf", "%s is not one of %s".formatted(text,
                    java.util.Arrays.toString(type.getEnumConstants())));
        }
    }

    PrintMethodResponse toResponse(PrintMethodService.View view) {
        PrintMethod m = view.method();
        PrintMethodSpec s = m.spec();
        List<PrintMethodResponse.Cell> cells = m.cells().stream()
                .sorted(java.util.Comparator
                        .comparing((com.stockflow.product.internal.domain.PrintMethodRule c) -> {
                            PrintProductType t = view.types().get(c.printProductTypeId());
                            return t == null ? Integer.MAX_VALUE : t.sortOrder();
                        })
                        .thenComparing(c -> {
                            PrintProductType t = view.types().get(c.printProductTypeId());
                            return t == null ? "" : t.code();
                        })
                        .thenComparing(com.stockflow.product.internal.domain.PrintMethodRule::layout))
                .map(c -> {
                    PrintProductType t = view.types().get(c.printProductTypeId());
                    PrintCellValues v = c.values();
                    return new PrintMethodResponse.Cell(c.id(), c.printProductTypeId(), t == null ? null : t.code(),
                            t == null ? null : t.name(), c.shape().name(), c.layout().name(), v.maxColours(),
                            m.maxColoursOf(c), v.frameWidthMm(), v.frameHeightMm(), name(v.seamMode()),
                            v.seamGapMm(), v.safeTopMm(), v.safeBottomMm(), v.safeSideMm(), v.bleedMm(),
                            c.version());
                })
                .toList();
        PrintMethodService.Usage u = view.usage();
        return new PrintMethodResponse(m.id(), m.code(), s.name(), m.status().name(), m.version(),
                s.inkMode().name(), s.maxColours(), s.whiteInk(), s.whiteCounts(), s.whiteUnderbase(),
                s.toneMode().name(), s.minLineMm(), s.minTextPt(), s.minReverseLineMm(), s.minReverseTextPt(),
                s.specialInks(), s.overLimitPolicy().name(), s.taperedCupArtwork().name(), s.customerNote(),
                s.sortOrder(), s.minOrderQuantity(), s.leadTimeDays(), s.plateLife().reuse().name(),
                s.plateLife().idleMonths(), s.plateLife().lifeUnits(), cells,
                new PrintMethodResponse.Usage(u.variants(), u.designs(), u.pendingReviews(), u.warehouses()));
    }

    PrintRuleChangeResponse toResponse(PrintRuleChangeService.ChangeView c) {
        return new PrintRuleChangeResponse(c.id(), c.changeSetId(), c.tier().name(), c.action(), c.printMethodId(),
                c.printMethodCode(), c.printProductTypeId(), c.printProductTypeCode(), c.variantId(),
                c.variantSku(), name(c.layout()), c.before(), c.after(), c.reason(), c.changedAt(),
                c.changedById(), c.changedByName(), c.printMaterialId(), c.printMaterialCode());
    }

    PrintMaterialResponse toResponse(PrintMaterialService.View view) {
        PrintMaterial m = view.material();
        return new PrintMaterialResponse(m.id(), m.code(), m.shape().name(), m.name(), m.tone().name(),
                m.customerNote(), m.sortOrder(), m.status().name(), m.version(), view.templateCount(),
                view.typeCodes());
    }

    PrintProductTypeResponse toResponse(PrintProductTypeService.View view) {
        PrintProductType t = view.type();
        return new PrintProductTypeResponse(t.id(), t.code(), t.shape().name(), t.name(), t.sortOrder(),
                t.materials().stream().sorted().toList(), t.status().name(), t.version(), view.variantCount());
    }

    PrintTypeMemberResponse toResponse(PrintProductTypeService.Member m) {
        return new PrintTypeMemberResponse(m.variant().id(), m.variant().sku(), m.variant().name(),
                m.variant().productId(), m.source().name(), m.templates().stream()
                .map(t -> new PrintTypeMemberResponse.TemplateRef(t.templateId(), t.code(), t.name(), t.active()))
                .toList());
    }

    UnmatchedPrintTemplateResponse toResponse(PrintProductTypeService.Unmatched u) {
        PrintOptionService.VariantInfo v = u.variant();
        return new UnmatchedPrintTemplateResponse(u.template().templateId(), u.template().code(),
                u.template().name(), u.template().active(), v == null ? null : v.id(), v == null ? null : v.sku(),
                v == null ? null : v.name(), v == null ? null : v.productId(), name(u.shape()), u.material(),
                name(u.problem()), u.manualType() == null ? null : u.manualType().id(),
                u.manualType() == null ? null : u.manualType().code(), u.optionCount());
    }

    PrintVariantTypeResponse toResponse(PrintProductTypeService.VariantTypeView v) {
        PrintProductType t = v.type();
        return new PrintVariantTypeResponse(v.choice().id(), v.variant().id(), v.variant().sku(),
                v.choice().printProductTypeId(), t == null ? null : t.code(), t == null ? null : t.name(),
                t == null ? null : t.status().name(), v.choice().version());
    }

    PrintVariantRuleResponse toResponse(PrintVariantRuleService.View view) {
        PrintVariantRule r = view.rule();
        PrintCellValues v = r.values();
        return new PrintVariantRuleResponse(r.id(), r.variantId(), view.variant() == null ? null : view.variant().sku(),
                r.printMethodId(), view.methodCode(), view.methodName(), r.layout().name(), r.allowed(),
                v.maxColours(), v.frameWidthMm(), v.frameHeightMm(), name(v.seamMode()), v.seamGapMm(),
                v.safeTopMm(), v.safeBottomMm(), v.safeSideMm(), v.bleedMm(), r.reason(), r.version());
    }

    EffectivePrintRulesResponse toResponse(PrintOptionService.VariantRules rules) {
        PrintOptionService.VariantInfo v = rules.variant();
        return new EffectivePrintRulesResponse(v.id(), v.sku(), v.name(), v.productId(), rules.templates().stream()
                .map(t -> {
                    PrintRuleResolver.Resolution r = t.resolution();
                    PrintProductType type = r.type();
                    PrintProductType manual = r.manualType();
                    return new EffectivePrintRulesResponse.Template(t.templateId(), t.code(), t.name(), t.active(),
                            name(r.template().shape()), r.template().material(),
                            type == null ? null : type.id(), type == null ? null : type.code(),
                            type == null ? null : type.name(), name(r.typeSource()), name(r.typeProblem()),
                            manual == null ? null : manual.id(), manual == null ? null : manual.code(),
                            r.options(), r.incomplete().stream()
                            .map(i -> new EffectivePrintRulesResponse.Incomplete(i.printMethodId(), i.methodCode(),
                                    i.layout().name(), i.field(), i.reason(), i.problem().name()))
                            .toList());
                })
                .toList());
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }
}
