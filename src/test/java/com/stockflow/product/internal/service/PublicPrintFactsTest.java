package com.stockflow.product.internal.service;

import com.stockflow.product.api.ProductStatus;
import com.stockflow.product.internal.domain.OverLimitPolicy;
import com.stockflow.product.internal.domain.PrintCellValues;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintInkMode;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRepository;
import com.stockflow.product.internal.domain.PrintMethodRule;
import com.stockflow.product.internal.domain.PrintMethodSpec;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import com.stockflow.product.internal.domain.PrintRuleResolver;
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.domain.PrintToneMode;
import com.stockflow.product.internal.domain.TaperedCupArtwork;
import com.stockflow.product.internal.entity.PrintAreaJpaEntity;
import com.stockflow.product.internal.entity.ProductJpaEntity;
import com.stockflow.product.internal.entity.VariantJpaEntity;
import com.stockflow.product.internal.repository.PrintAreaJpaRepository;
import com.stockflow.product.internal.repository.ProductJpaRepository;
import com.stockflow.product.internal.repository.VariantJpaRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PublicPrintFactsTest {

    private final PrintMethodRepository methods = mock(PrintMethodRepository.class);
    private final PrintProductTypeRepository types = mock(PrintProductTypeRepository.class);
    private final PrintOptionService options = mock(PrintOptionService.class);
    private final VariantJpaRepository variants = mock(VariantJpaRepository.class);
    private final ProductJpaRepository products = mock(ProductJpaRepository.class);
    private final PrintAreaJpaRepository areas = mock(PrintAreaJpaRepository.class);

    private PublicPrintFacts facts() {
        return new PublicPrintFacts(methods, types, options, variants, products, areas);
    }

    private static PrintMethodSpec spec(String name, int colours, int sort, Integer moq, Integer lead) {
        return new PrintMethodSpec(name, PrintInkMode.SPOT, colours, true, true, true, PrintToneMode.SOLID,
                new BigDecimal("0.35"), new BigDecimal("8"), new BigDecimal("0.50"), new BigDecimal("10"), true,
                OverLimitPolicy.BLOCK, TaperedCupArtwork.FLAT_DEVELOPED, "Màu đơn sắc", sort, moq, lead);
    }

    private static PrintCellValues cell(Integer colours) {
        BigDecimal three = new BigDecimal("3");
        return new PrintCellValues(colours, new BigDecimal("60"), null, null, null, three, three, three, BigDecimal.ZERO);
    }

    @Test
    void activeMethodsWithTheirColourLimitLayoutsPerActiveTypeAndDeclaredFigures() {
        UUID cup = UUID.randomUUID();
        UUID oldCup = UUID.randomUUID();
        when(types.findAll()).thenReturn(List.of(
                new PrintProductType(cup, "PAPER_CUP", PrintShape.CUP, "Ly giấy", 1, PrintConfigStatus.ACTIVE, 0, Set.of()),
                new PrintProductType(oldCup, "OLD_CUP", PrintShape.CUP, "Ly cũ", 2, PrintConfigStatus.INACTIVE, 0,
                        Set.of())));
        PrintMethod screen = new PrintMethod(UUID.randomUUID(), "SCREEN", spec("In lụa", 3, 20, 5000, 14),
                PrintConfigStatus.ACTIVE, 0, List.of(
                new PrintMethodRule(UUID.randomUUID(), cup, PrintShape.CUP, PrintLayout.TWO_SIDES, cell(2), 0),
                new PrintMethodRule(UUID.randomUUID(), cup, PrintShape.CUP, PrintLayout.ONE_SIDE, cell(null), 0),
                new PrintMethodRule(UUID.randomUUID(), oldCup, PrintShape.CUP, PrintLayout.ONE_SIDE, cell(null), 0)));
        PrintMethod offset = new PrintMethod(UUID.randomUUID(), "OFFSET", spec("In offset", 4, 10, null, null),
                PrintConfigStatus.ACTIVE, 0, List.of());
        PrintMethod retired = new PrintMethod(UUID.randomUUID(), "FLEXO", spec("In flexo", 6, 5, null, null),
                PrintConfigStatus.INACTIVE, 0, List.of());
        when(methods.findAll()).thenReturn(List.of(screen, offset, retired));

        PublicPrintFacts.Facts facts = facts().facts();

        assertThat(facts.productTypes()).extracting(PublicPrintFacts.Type::code).containsExactly("PAPER_CUP");
        assertThat(facts.methods()).extracting(PublicPrintFacts.Method::code).containsExactly("OFFSET", "SCREEN");
        PublicPrintFacts.Method silk = facts.methods().get(1);
        assertThat(silk.minOrderQuantity()).isEqualTo(5000);
        assertThat(silk.leadTimeDays()).isEqualTo(14);
        assertThat(silk.maxColours()).isEqualTo(3);
        assertThat(silk.offers()).containsExactly(
                new PublicPrintFacts.Offer("PAPER_CUP", PrintLayout.ONE_SIDE, 3, new BigDecimal("60.00"), null),
                new PublicPrintFacts.Offer("PAPER_CUP", PrintLayout.TWO_SIDES, 2, new BigDecimal("60.00"), null));
        assertThat(facts.methods().get(0).minOrderQuantity()).isNull();
    }

    private static PrintOptionService.TemplateRule rule(UUID templateId, String code, String name, UUID variantId,
                                                        PrintProductType type) {
        return new PrintOptionService.TemplateRule(templateId, code, name, true, variantId,
                new PrintRuleResolver.Resolution(null, type, type == null ? null : PrintRuleResolver.TypeSource.AUTOMATIC,
                        type == null ? PrintRuleResolver.TypeProblem.NO_ACTIVE_TYPE : null, null, List.of(), List.of()));
    }

    private static VariantJpaEntity variant(UUID id, UUID productId, String sku, String name, int position,
                                            boolean published) {
        VariantJpaEntity v = mock(VariantJpaEntity.class);
        when(v.getId()).thenReturn(id);
        when(v.getProductId()).thenReturn(productId);
        when(v.getSku()).thenReturn(sku);
        when(v.getName()).thenReturn(name);
        when(v.getPosition()).thenReturn(position);
        when(v.isPublished()).thenReturn(published);
        return v;
    }

    private static PrintAreaJpaEntity area(UUID templateId, String code, String width, String height, String shape) {
        PrintAreaJpaEntity a = mock(PrintAreaJpaEntity.class);
        when(a.getTemplateId()).thenReturn(templateId);
        when(a.getCode()).thenReturn(code);
        when(a.getName()).thenReturn("Thân ly");
        when(a.getWidthMm()).thenReturn(new BigDecimal(width));
        when(a.getHeightMm()).thenReturn(new BigDecimal(height));
        when(a.getShape()).thenReturn(Map.of("type", shape));
        return a;
    }

    @Test
    void aTypeListsItsPublishedTemplatesWithTheirStoredPrintAreasAndNothingUnpublished() {
        UUID cupId = UUID.randomUUID();
        PrintProductType cup = new PrintProductType(cupId, "PAPER_CUP", PrintShape.CUP, "Ly giấy", 1,
                PrintConfigStatus.ACTIVE, 0, Set.of());
        when(types.findAll()).thenReturn(List.of(cup));
        when(methods.findAll()).thenReturn(List.of());
        UUID product = UUID.randomUUID();
        UUID hidden = UUID.randomUUID();
        UUID v12 = UUID.randomUUID();
        UUID v16 = UUID.randomUUID();
        UUID vDraft = UUID.randomUUID();
        UUID vHidden = UUID.randomUUID();
        UUID vNoType = UUID.randomUUID();
        UUID t12 = UUID.randomUUID();
        UUID t16 = UUID.randomUUID();
        when(options.activeTemplatesUnder(any())).thenReturn(List.of(
                rule(t16, "STD", "Mẫu 16 oz", v16, cup),
                rule(t12, "STD", "Mẫu 12 oz", v12, cup),
                rule(UUID.randomUUID(), "STD", "Nháp", vDraft, cup),
                rule(UUID.randomUUID(), "STD", "Ẩn", vHidden, cup),
                rule(UUID.randomUUID(), "STD", "Không loại", vNoType, null)));
        List<VariantJpaEntity> found = List.of(
                variant(v12, product, "LY-12", "12 oz", 0, true),
                variant(v16, product, "LY-16", "16 oz", 1, true),
                variant(vDraft, product, "LY-20", "20 oz", 2, false),
                variant(vHidden, hidden, "LY-X", "X", 0, true));
        when(variants.findAllById(anyCollection())).thenReturn(found);
        ProductJpaEntity published = mock(ProductJpaEntity.class);
        when(published.getId()).thenReturn(product);
        when(published.getName()).thenReturn("Ly giấy");
        when(published.getStatus()).thenReturn(ProductStatus.PUBLISHED);
        ProductJpaEntity draft = mock(ProductJpaEntity.class);
        when(draft.getId()).thenReturn(hidden);
        when(draft.getStatus()).thenReturn(ProductStatus.DRAFT);
        when(products.findAllById(anyCollection())).thenReturn(List.of(published, draft));
        List<PrintAreaJpaEntity> stored = List.of(
                area(t12, "BODY", "251.40", "96.00", "annular-sector"),
                area(t16, "BODY", "280.10", "120.50", "annular-sector"));
        when(areas.findByTemplateIdInOrderByTemplateIdAscSortOrderAsc(anyCollection())).thenReturn(stored);

        PublicPrintFacts.Type type = facts().facts().productTypes().get(0);

        assertThat(type.templates()).containsExactly(
                new PublicPrintFacts.Template("Mẫu 12 oz", "12 oz", List.of(new PublicPrintFacts.Area("BODY",
                        "Thân ly", new BigDecimal("251.40"), new BigDecimal("96.00"), "annular-sector"))),
                new PublicPrintFacts.Template("Mẫu 16 oz", "16 oz", List.of(new PublicPrintFacts.Area("BODY",
                        "Thân ly", new BigDecimal("280.10"), new BigDecimal("120.50"), "annular-sector"))));
    }
}
