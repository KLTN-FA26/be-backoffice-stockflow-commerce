package com.stockflow.product.internal.service;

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
import com.stockflow.product.internal.domain.PrintShape;
import com.stockflow.product.internal.domain.PrintToneMode;
import com.stockflow.product.internal.domain.TaperedCupArtwork;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PublicPrintFactsTest {

    private final PrintMethodRepository methods = mock(PrintMethodRepository.class);
    private final PrintProductTypeRepository types = mock(PrintProductTypeRepository.class);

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

        PublicPrintFacts.Facts facts = new PublicPrintFacts(methods, types).facts();

        assertThat(facts.productTypes()).extracting(PublicPrintFacts.Type::code).containsExactly("PAPER_CUP");
        assertThat(facts.methods()).extracting(PublicPrintFacts.Method::code).containsExactly("OFFSET", "SCREEN");
        PublicPrintFacts.Method silk = facts.methods().get(1);
        assertThat(silk.minOrderQuantity()).isEqualTo(5000);
        assertThat(silk.leadTimeDays()).isEqualTo(14);
        assertThat(silk.maxColours()).isEqualTo(3);
        assertThat(silk.offers()).containsExactly(
                new PublicPrintFacts.Offer("PAPER_CUP", PrintLayout.ONE_SIDE, 3),
                new PublicPrintFacts.Offer("PAPER_CUP", PrintLayout.TWO_SIDES, 2));
        assertThat(facts.methods().get(0).minOrderQuantity()).isNull();
    }
}
