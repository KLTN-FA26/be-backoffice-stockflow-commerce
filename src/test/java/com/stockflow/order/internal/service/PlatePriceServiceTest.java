package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.contracts.PlatePriceSaved;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.entity.PlatePriceChangeJpaEntity;
import com.stockflow.order.internal.entity.PlatePriceJpaEntity;
import com.stockflow.order.internal.repository.PlatePriceChangeJpaRepository;
import com.stockflow.order.internal.repository.PlatePriceJpaRepository;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.product.api.PrintProductTypeSummary;
import com.stockflow.product.api.PrintProductTypes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A price saved or removed: the lock before the row is read, the version checked under it, one history row, and the
 * event that prices the sets afterwards - for a save only.
 */
class PlatePriceServiceTest {

    private static final UUID MANAGER = UUID.randomUUID();
    private static final UUID CUP = UUID.randomUUID();
    private static final BigDecimal PRICE = new BigDecimal("500000");

    private final PlatePriceJpaRepository prices = mock(PlatePriceJpaRepository.class);
    private final PlatePriceChangeJpaRepository changes = mock(PlatePriceChangeJpaRepository.class);
    private final PlatePricing pricing = mock(PlatePricing.class);
    private final PlateUsageQuery usage = mock(PlateUsageQuery.class);
    private final PrintMethods methods = mock(PrintMethods.class);
    private final PrintProductTypes types = mock(PrintProductTypes.class);
    private final IdentityService identity = mock(IdentityService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final PlatePriceService service = new PlatePriceService(prices, changes, pricing, usage, methods, types,
            identity, events, Clock.fixed(Instant.parse("2026-12-23T03:00:00Z"), ZoneOffset.UTC));

    private final PrintMethodSummary flexo = new PrintMethodSummary(UUID.randomUUID(), "FLEXO", "In flexo", "ACTIVE",
            null, 1);
    private final PrintProductTypeSummary cup = new PrintProductTypeSummary(CUP, "PAPER_CUP", "Ly giấy", "CUP", 1,
            "ACTIVE");

    @BeforeEach
    void catalogue() {
        when(methods.all()).thenReturn(List.of(flexo));
        when(methods.methodByCode("FLEXO")).thenReturn(Optional.of(flexo));
        when(methods.methodByCode("NONE")).thenReturn(Optional.empty());
        when(types.all()).thenReturn(List.of(cup));
        when(types.find(CUP)).thenReturn(Optional.of(cup));
        when(prices.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(identity.displayNames(any())).thenReturn(Map.of(MANAGER, "Sales Manager"));
    }

    private static PlatePriceService.PutCommand put(UUID type, BigDecimal price, Long version) {
        return new PlatePriceService.PutCommand("FLEXO", type, price, version, "  báo giá mới ");
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    private PlatePriceJpaEntity stored(BigDecimal price) {
        PlatePriceJpaEntity row = new PlatePriceJpaEntity(UUID.randomUUID(), "FLEXO", null, price, MANAGER);
        when(prices.findByMethodCodeAndPrintProductTypeIdIsNull("FLEXO")).thenReturn(Optional.of(row));
        when(prices.methodCodeOf(row.getId())).thenReturn(Optional.of("FLEXO"));
        when(prices.findById(row.getId())).thenReturn(Optional.of(row));
        return row;
    }

    private PlatePriceChangeJpaEntity logged() {
        ArgumentCaptor<PlatePriceChangeJpaEntity> log = ArgumentCaptor.forClass(PlatePriceChangeJpaEntity.class);
        verify(changes).saveAndFlush(log.capture());
        return log.getValue();
    }

    @Test
    @DisplayName("a first price: locked, written, one CREATE row with the note, the sets told")
    void create() {
        when(prices.findByMethodCodeAndPrintProductTypeId("FLEXO", CUP)).thenReturn(Optional.empty());
        service.put(put(CUP, PRICE, null), MANAGER);

        var order = inOrder(pricing, prices);
        order.verify(pricing).lockForSaving("FLEXO");
        order.verify(prices).findByMethodCodeAndPrintProductTypeId("FLEXO", CUP);
        PlatePriceChangeJpaEntity change = logged();
        assertThat(change.getAction()).isEqualTo("CREATE");
        assertThat(change.getUnitPriceBefore()).isNull();
        assertThat(change.getUnitPriceAfter()).isEqualByComparingTo(PRICE);
        assertThat(change.getNote()).isEqualTo("báo giá mới");
        assertThat(change.getChangedBy()).isEqualTo(MANAGER);
        verify(events).publishEvent(new PlatePriceSaved("FLEXO", CUP, MANAGER));
    }

    @Test
    @DisplayName("changed: before and after kept; the same price again writes nothing and tells nobody")
    void change() {
        PlatePriceJpaEntity row = stored(PRICE);
        service.put(put(null, new BigDecimal("500000.0"), row.getVersion()), MANAGER);
        verify(changes, never()).saveAndFlush(any());
        verify(events, never()).publishEvent(any(Object.class));

        service.put(put(null, new BigDecimal("600000"), row.getVersion()), MANAGER);
        PlatePriceChangeJpaEntity change = logged();
        assertThat(change.getAction()).isEqualTo("UPDATE");
        assertThat(change.getUnitPriceBefore()).isEqualByComparingTo(PRICE);
        assertThat(change.getUnitPriceAfter()).isEqualByComparingTo("600000");
        assertThat(row.getUnitPrice()).isEqualByComparingTo("600000");
        verify(events).publishEvent(new PlatePriceSaved("FLEXO", null, MANAGER));
    }

    @Test
    @DisplayName("a version that is not the stored one, creating a price that exists, or changing one that is gone: "
            + "refused, nothing written")
    void stale() {
        assertThatThrownBy(() -> service.put(put(null, PRICE, 0L), MANAGER)).as("gone")
                .extracting(PlatePriceServiceTest::code).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        PlatePriceJpaEntity row = stored(PRICE);
        for (Long sent : new Long[] {null, row.getVersion() + 1}) {
            assertThatThrownBy(() -> service.put(put(null, new BigDecimal("600000"), sent), MANAGER))
                    .extracting(PlatePriceServiceTest::code).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        }
        assertThatThrownBy(() -> service.delete(row.getId(), row.getVersion() + 1, MANAGER))
                .extracting(PlatePriceServiceTest::code).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        verify(prices, never()).saveAndFlush(any());
        verify(prices, never()).delete(any(PlatePriceJpaEntity.class));
        verify(changes, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("removed: a DELETE row, and no set is told - none changes")
    void remove() {
        PlatePriceJpaEntity row = stored(PRICE);
        service.delete(row.getId(), row.getVersion(), MANAGER);
        verify(pricing).lockForSaving("FLEXO");
        verify(prices).delete(row);
        PlatePriceChangeJpaEntity change = logged();
        assertThat(change.getAction()).isEqualTo("DELETE");
        assertThat(change.getUnitPriceBefore()).isEqualByComparingTo(PRICE);
        assertThat(change.getUnitPriceAfter()).isNull();
        verify(events, never()).publishEvent(any(Object.class));

        UUID unknown = UUID.randomUUID();
        when(prices.methodCodeOf(unknown)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.delete(unknown, 0, MANAGER)).extracting(PlatePriceServiceTest::code)
                .isEqualTo(ErrorCode.PLATE_PRICE_NOT_FOUND);
    }

    @Test
    @DisplayName("a price that is no price, an unknown method, an unknown type")
    void refused() {
        assertThatThrownBy(() -> service.put(put(null, BigDecimal.ZERO, null), MANAGER))
                .extracting(PlatePriceServiceTest::code).isEqualTo(ErrorCode.PLATE_PRICE_INVALID);
        assertThatThrownBy(() -> service.put(new PlatePriceService.PutCommand("FLEXO", null, PRICE, null,
                "x".repeat(501)), MANAGER)).extracting(PlatePriceServiceTest::code)
                .isEqualTo(ErrorCode.PLATE_PRICE_INVALID);
        assertThatThrownBy(() -> service.put(new PlatePriceService.PutCommand("NONE", null, PRICE, null, null), MANAGER))
                .extracting(PlatePriceServiceTest::code).isEqualTo(ErrorCode.PRINT_METHOD_NOT_FOUND);
        UUID unknown = UUID.randomUUID();
        when(types.find(unknown)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.put(put(unknown, PRICE, null), MANAGER))
                .extracting(PlatePriceServiceTest::code).isEqualTo(ErrorCode.PRINT_PRODUCT_TYPE_NOT_FOUND);
        verify(pricing, never()).lockForSaving(any());
    }

    @Test
    @DisplayName("the list: every method, priced or not, with the sets waiting for a price")
    void list() {
        PlatePriceJpaEntity general = new PlatePriceJpaEntity(UUID.randomUUID(), "FLEXO", null, PRICE, MANAGER);
        PlatePriceJpaEntity ofCups = new PlatePriceJpaEntity(UUID.randomUUID(), "FLEXO", CUP, new BigDecimal("700000"),
                MANAGER);
        when(methods.all()).thenReturn(List.of(flexo, new PrintMethodSummary(UUID.randomUUID(), "OFFSET", "In offset",
                "INACTIVE", null, 2)));
        when(prices.findAll()).thenReturn(List.of(ofCups, general));
        when(usage.waitingForPrice()).thenReturn(Map.of("OFFSET", 3));

        PlatePriceService.ListView list = service.list();
        assertThat(list.methods()).extracting(PlatePriceService.MethodView::code).containsExactly("FLEXO", "OFFSET");
        PlatePriceService.MethodView priced = list.methods().get(0);
        assertThat(priced.general().unitPrice()).isEqualByComparingTo(PRICE);
        assertThat(priced.general().updatedByName()).isEqualTo("Sales Manager");
        assertThat(priced.waitingSets()).isZero();
        assertThat(priced.byProductType()).singleElement().satisfies(row -> {
            assertThat(row.productTypeId()).isEqualTo(CUP);
            assertThat(row.productTypeName()).isEqualTo("Ly giấy");
        });
        assertThat(list.methods().get(1).general()).isNull();
        assertThat(list.methods().get(1).waitingSets()).isEqualTo(3);
        assertThat(list.productTypes()).singleElement().satisfies(t -> assertThat(t.code()).isEqualTo("PAPER_CUP"));
    }
}
