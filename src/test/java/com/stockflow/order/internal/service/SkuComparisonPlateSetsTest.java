package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.design.api.DesignPrints;
import com.stockflow.order.internal.domain.PlateSetStatus;
import com.stockflow.order.internal.repository.CostRequestJpaRepository;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SOAT-CODE-3 #11: the previous SKU's plate sets are its own, by exact code, even when its code begins the codes of
 * more newer SKUs than a page of the plate set list holds.
 */
class SkuComparisonPlateSetsTest {

    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final CustomerSku PARENT = new CustomerSku(UUID.randomUUID(), UUID.randomUUID(), "LY-1", "Ly 1",
            CUSTOMER, null, null, null, "ACTIVE");
    private static final CustomerSku CURRENT = new CustomerSku(UUID.randomUUID(), UUID.randomUUID(), "LY-1-R2",
            "Ly 1 R2", CUSTOMER, null, null, null, "ACTIVE");
    private static final CurrentUser SALES = new CurrentUser(UUID.randomUUID(), "sales", Set.of(Role.SALES_STAFF),
            Set.of(), DataScope.ALL, Set.of(), Set.of());

    private final CustomerSkus customerSkus = mock(CustomerSkus.class);
    private final SkuRevisions revisions = mock(SkuRevisions.class);
    private final DesignPrints prints = mock(DesignPrints.class);
    private final PlateSetService plateSets = mock(PlateSetService.class);
    private final PlateUsageQuery usage = mock(PlateUsageQuery.class);
    private final SkuComparisonService service = new SkuComparisonService(customerSkus, revisions, prints,
            mock(SkuCostSheetJpaRepository.class), mock(CostRequestJpaRepository.class),
            mock(CustomerOwnership.class), plateSets, usage);

    @BeforeEach
    void skus() {
        when(customerSkus.find(CURRENT.sku())).thenReturn(Optional.of(CURRENT));
        when(revisions.parentOf(CURRENT)).thenReturn(Optional.of(PARENT));
        when(prints.ofSnapshots(any())).thenReturn(Map.of());
    }

    @Test
    @DisplayName("Sixty sets of SKUs whose codes begin with the previous SKU's come first in the list: its own two, on "
            + "the second page, are still shown, and nothing else")
    void ownSetsPastTheFirstPage() {
        UUID own1 = UUID.randomUUID();
        UUID own2 = UUID.randomUUID();
        when(usage.setsOfSkus(List.of(PARENT.sku()))).thenReturn(Map.of(PARENT.sku(), List.of(own1, own2)));
        List<PlateSetService.PlateSetView> all = new ArrayList<>();
        IntStream.range(0, 60).forEach(i -> all.add(view(UUID.randomUUID())));
        all.add(55, view(own1));
        all.add(view(own2));
        when(plateSets.list(any(), anyInt(), anyInt())).thenAnswer(call -> {
            int page = call.getArgument(1);
            int size = call.getArgument(2);
            List<PlateSetService.PlateSetView> items = all.subList(Math.min(all.size(), page * size),
                    Math.min(all.size(), (page + 1) * size));
            return new PageResponse<>(items, page, size, all.size(), (all.size() + size - 1) / size,
                    (page + 1) * size < all.size(), page > 0);
        });

        assertThat(service.forSales(SALES, CURRENT.sku()).parentPlateSets())
                .extracting(SkuComparisonService.SalesPlateSetSide::id).containsExactly(own1, own2);
        verify(plateSets).list(eq(new PlateSetService.Filter(null, null, null, PARENT.sku(), null)), eq(1),
                anyInt());
    }

    @Test
    @DisplayName("A previous SKU with no set of its own: no list read at all")
    void noOwnSet() {
        when(usage.setsOfSkus(List.of(PARENT.sku()))).thenReturn(Map.of());
        assertThat(service.forSales(SALES, CURRENT.sku()).parentPlateSets()).isEmpty();
        verify(plateSets, never()).list(any(), anyInt(), anyInt());
    }

    private static PlateSetService.PlateSetView view(UUID id) {
        return new PlateSetService.PlateSetView(id, List.of(), null, null, 0, null, null, false,
                PlateSetStatus.NOT_MADE, false, null, null, null, null, 0, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, 0, List.of(), List.of(), null, null, List.of());
    }
}
