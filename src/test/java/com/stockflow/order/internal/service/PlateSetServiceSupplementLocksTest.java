package com.stockflow.order.internal.service;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.stockflow.design.api.DesignPrints;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.order.internal.repository.PlateSetChangeJpaRepository;
import com.stockflow.order.internal.repository.PlateSetJpaRepository;
import com.stockflow.order.internal.repository.PlateSetLocks;
import com.stockflow.order.internal.repository.PlateSettingJpaRepository;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.order.internal.repository.ProductionOrderReferences;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.PrintMethods;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

/**
 * SOAT-CODE-15 P5: a supplement takes the plate locks only when a plate making is involved - a plain one serialises
 * with nothing - and, when one is, all of them in the one sorted round (SOAT-CODE-14 M2).
 */
class PlateSetServiceSupplementLocksTest {

    private static final UUID ORDER = UUID.fromString("01900000-0000-7000-8000-000000000001");
    private static final UUID SET = UUID.fromString("01900000-0000-7000-8000-000000000002");

    private final PlateSetJpaRepository sets = mock(PlateSetJpaRepository.class);
    private final PlateUsageQuery usage = mock(PlateUsageQuery.class);
    private PlateSetService service;

    @BeforeEach
    void setUp() {
        service = new PlateSetService(sets, mock(PlateSetLocks.class), mock(PlateSetChangeJpaRepository.class),
                mock(PlateSettingJpaRepository.class), usage, mock(PrintMethods.class), mock(CustomerSkus.class),
                mock(WarehouseDirectory.class), mock(WorkshopRepository.class), mock(WorkshopService.class),
                mock(ProductionOrderReferences.class), mock(IdentityService.class),
                mock(DesignPrints.class), mock(PlatePricing.class), mock(ApplicationEventPublisher.class), Clock.systemUTC());
        when(usage.setsCarryingFeeOf(ORDER)).thenReturn(List.of());
    }

    @Test
    @DisplayName("No plate fee on either side, no set carried or charged, no SKU printing with a making: no plate lock")
    void aPlainSupplementTakesNoPlateLock() {
        service.lockForSupplement(ORDER, Set.of("SKU-B", "SKU-A"), Set.of(), false);

        verify(sets, never()).lockKey(anyString());
    }

    @Test
    @DisplayName("A SKU printing with a set someone pays for: every SKU's lock, in order")
    void aSkuPrintingWithAMakingTakesTheLocksSorted() {
        when(usage.printsWithMaking(Set.of("SKU-B", "SKU-A"))).thenReturn(true);

        service.lockForSupplement(ORDER, Set.of("SKU-B", "SKU-A"), Set.of(), false);

        var order = org.mockito.Mockito.inOrder(sets);
        order.verify(sets).lockKey("plate-set:SKU-A");
        order.verify(sets).lockKey("plate-set:SKU-B");
    }

    @Test
    @DisplayName("A plate fee line on the supplement, a set it charges or a fee line of the order: the locks are taken")
    void aPlateFeeOnEitherSideTakesTheLocks() {
        service.lockForSupplement(ORDER, Set.of("SKU-A"), Set.of(), true);
        verify(sets).lockKey("plate-set:SKU-A");

        service.lockForSupplement(ORDER, Set.of("SKU-C"), Set.of(SET), false);
        verify(sets).lockKey("plate-set:SKU-C");

        when(usage.hasPlateFeeLine(ORDER)).thenReturn(true);
        service.lockForSupplement(ORDER, Set.of("SKU-D"), Set.of(), false);
        verify(sets).lockKey("plate-set:SKU-D");
    }
}
