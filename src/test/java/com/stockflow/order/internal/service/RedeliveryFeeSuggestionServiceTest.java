package com.stockflow.order.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.api.DeliveryFailureReason;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderNumber;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.RedeliveryMode;
import com.stockflow.order.internal.entity.DeliveryFailureFeeSuggestionJpaEntity;
import com.stockflow.order.internal.repository.DeliveryFailureFeeSuggestionJpaRepository;
import com.stockflow.order.spi.QuoteShippingEstimator;
import com.stockflow.product.api.CustomerSkus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The redelivery fee suggestion (redelivery spec §3.9, r2): the case's units in whole cartons measured from the
 * catalogue, the sources asked in turn until one prices the trip, the answer stored append-only with its basis - and
 * refused for a case that waits for no decision or a batch that is not the next.
 */
class RedeliveryFeeSuggestionServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-02T03:00:00Z");

    private final OrderRepository orders = mock(OrderRepository.class);
    private final DeliveryFailureCases cases = mock(DeliveryFailureCases.class);
    private final DeliveryBatchService batches = mock(DeliveryBatchService.class);
    private final UomConversionService units = mock(UomConversionService.class);
    private final DeliveryFailureFeeSuggestionJpaRepository suggestions =
            mock(DeliveryFailureFeeSuggestionJpaRepository.class);
    private final IdentityService identities = mock(IdentityService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final List<QuoteShippingEstimator.Carton> asked = new ArrayList<>();

    private final UUID salesId = UUID.randomUUID();
    private final CurrentUser sales = new CurrentUser(salesId, "sales", Set.of(Role.SALES_STAFF), Set.of(),
            DataScope.ALL, Set.of(), Set.of());
    private final UUID orderId = UUID.randomUUID();
    private final UUID lineId = UUID.randomUUID();
    private final UUID batch1 = UUID.randomUUID();
    private final UUID batch2 = UUID.randomUUID();
    private final Order order = mock(Order.class);
    private DeliveryFailureCase failure;

    @BeforeEach
    void anOpenCase() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        OrderLine line = mock(OrderLine.class);
        when(line.id()).thenReturn(lineId);
        when(line.sku()).thenReturn(new Sku("CUP-A"));
        when(line.unitsPerCarton()).thenReturn(50);
        when(order.id()).thenReturn(new OrderId(orderId));
        when(order.orderNumber()).thenReturn(OrderNumber.of(LocalDate.of(2026, 11, 2), 7));
        when(order.lines()).thenReturn(List.of(line));
        when(order.owesUnitsOf(any())).thenReturn(true);
        when(orders.findById(new OrderId(orderId))).thenReturn(Optional.of(order));
        failure = DeliveryFailureCase.open(UUID.randomUUID(), orderId, UUID.randomUUID(), batch1, UUID.randomUUID(),
                "RR-1", UUID.randomUUID(), DeliveryFailureReason.CUSTOMER_ABSENT, null, Map.of(lineId, 200), List.of(),
                NOW.minusSeconds(3600));
        when(cases.find(failure.id())).thenReturn(Optional.of(failure));
        when(units.conversionsOf(any())).thenReturn(Map.of("CUP-A", List.of(new UomConversion(UUID.randomUUID(), null,
                "CTN", 50, new BigDecimal("6.5"), new BigDecimal("50"), new BigDecimal("40"), new BigDecimal("30"),
                true, 0))));
        when(suggestions.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(identities.displayNames(any())).thenReturn(Map.of(salesId, "Lan Sales"));
    }

    private RedeliveryFeeSuggestionService service(RedeliveryFeeSource... sources) {
        return new RedeliveryFeeSuggestionService(orders, cases, batches, units, mock(CustomerSkus.class),
                List.of(sources), suggestions, identities, json, Clock.fixed(NOW, ZoneOffset.UTC), transactions);
    }

    /** A source answering {@code amount} (null: not priced), remembering the cartons it was asked. */
    private RedeliveryFeeSource answering(String amount) {
        return question -> {
            asked.addAll(question.returned());
            return Optional.of(new RedeliveryFeeSource.SourcedFee(amount == null ? null : new BigDecimal(amount),
                    amount == null ? null : "VND", "VEHICLE_RENTAL_ESTIMATE", amount == null ? "NO_PRICED_VEHICLE" : null,
                    List.of(), List.of()));
        };
    }

    private DeliveryFailureFeeSuggestionJpaEntity stored() {
        ArgumentCaptor<DeliveryFailureFeeSuggestionJpaEntity> row =
                ArgumentCaptor.forClass(DeliveryFailureFeeSuggestionJpaEntity.class);
        verify(suggestions).saveAndFlush(row.capture());
        return row.getValue();
    }

    @Test
    @DisplayName("OWN_TRIP: the case's units in whole cartons are asked; the priced answer is stored with its basis")
    void anOwnTripIsSuggestedAndStored() {
        var suggestion = service(answering("1800000")).suggest(sales, orderId, failure.id(), RedeliveryMode.OWN_TRIP,
                null);

        assertThat(asked).singleElement().satisfies(c -> {
            assertThat(c.ref()).isEqualTo("CUP-A");
            assertThat(c.count()).as("200 units, 50 a carton").isEqualTo(4);
        });
        assertThat(suggestion.amount()).isEqualByComparingTo("1800000");
        assertThat(suggestion.withReturnedGoods().cartons()).isEqualTo(4);
        assertThat(suggestion.nextBatchAlone()).isNull();
        assertThat(suggestion.computedByName()).isEqualTo("Lan Sales");
        DeliveryFailureFeeSuggestionJpaEntity row = stored();
        assertThat(row.getCaseId()).isEqualTo(failure.id());
        assertThat(row.getMode()).isEqualTo("OWN_TRIP");
        assertThat(row.getTravelsWithBatchId()).isNull();
        assertThat(row.getAmount()).isEqualByComparingTo("1800000");
        assertThat(row.getBasis().path("withReturnedGoods").path("cartons").asLong()).isEqualTo(4);
    }

    @Test
    @DisplayName("the chain stops at the first source that prices; none prices: the first answer, with its reason")
    void theFirstSourceThatPricesWins() {
        RedeliveryFeeSource never = question -> Optional.empty();
        var priced = service(never, answering(null), answering("700000")).suggest(sales, orderId, failure.id(),
                RedeliveryMode.OWN_TRIP, null);
        assertThat(priced.amount()).isEqualByComparingTo("700000");

        var unpriced = service(answering(null)).suggest(sales, orderId, failure.id(), RedeliveryMode.OWN_TRIP, null);
        assertThat(unpriced.amount()).isNull();
        assertThat(unpriced.notPricedBecause()).isEqualTo("NO_PRICED_VEHICLE");
    }

    @Test
    @DisplayName("WITH_NEXT_BATCH: the next unreleased batch, as named; another batch or none is refused, nothing stored")
    void withTheNextBatch() {
        when(batches.rideableAfter(org.mockito.ArgumentMatchers.eq(order), org.mockito.ArgumentMatchers.eq(batch1), org.mockito.ArgumentMatchers.any())).thenReturn(Optional.of(new DeliveryBatch(batch2, 2, null,
                null, List.of(new DeliveryBatch.Line(UUID.randomUUID(), lineId, 6)))));
        var suggestion = service(answering("0")).suggest(sales, orderId, failure.id(),
                RedeliveryMode.WITH_NEXT_BATCH, batch2);
        assertThat(suggestion.travelsWithBatchSeq()).isEqualTo(2);
        assertThat(suggestion.withReturnedGoods().cartons()).as("the returned 4 with the batch's 6").isEqualTo(10);
        assertThat(suggestion.nextBatchAlone().cartons()).isEqualTo(6);

        BusinessException other = catchThrowableOfType(BusinessException.class, () -> service(answering("0"))
                .suggest(sales, orderId, failure.id(), RedeliveryMode.WITH_NEXT_BATCH, UUID.randomUUID()));
        assertThat(other.errorCode()).isEqualTo(ErrorCode.DELIVERY_BATCH_NOT_NEXT);
        when(batches.rideableAfter(org.mockito.ArgumentMatchers.eq(order), org.mockito.ArgumentMatchers.eq(batch1), org.mockito.ArgumentMatchers.any())).thenReturn(Optional.empty());
        BusinessException none = catchThrowableOfType(BusinessException.class, () -> service(answering("0"))
                .suggest(sales, orderId, failure.id(), RedeliveryMode.WITH_NEXT_BATCH, batch2));
        assertThat(none.errorCode()).isEqualTo(ErrorCode.DELIVERY_FAILURE_NO_NEXT_BATCH);
    }

    @Test
    @DisplayName("a case decided, or whose units the order does not owe, has no fee to suggest")
    void onlyACaseThatWaits() {
        when(order.owesUnitsOf(any())).thenReturn(false);
        BusinessException refused = catchThrowableOfType(BusinessException.class, () -> service(answering("1"))
                .suggest(sales, orderId, failure.id(), RedeliveryMode.OWN_TRIP, null));
        assertThat(refused.errorCode()).isEqualTo(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION);
        verify(suggestions, never()).saveAndFlush(any());

        BusinessException unknown = catchThrowableOfType(BusinessException.class, () -> service(answering("1"))
                .suggest(sales, UUID.randomUUID(), failure.id(), RedeliveryMode.OWN_TRIP, null));
        assertThat(unknown.errorCode()).isEqualTo(ErrorCode.DELIVERY_FAILURE_CASE_NOT_FOUND);
    }

    @Test
    @DisplayName("no returned carton can be measured: no source asked, stored as NOTHING_ESTIMABLE")
    void nothingToMeasure() {
        when(units.conversionsOf(any())).thenReturn(Map.of());
        var suggestion = service(answering("1")).suggest(sales, orderId, failure.id(), RedeliveryMode.OWN_TRIP, null);
        assertThat(asked).isEmpty();
        assertThat(suggestion.amount()).isNull();
        assertThat(suggestion.notPricedBecause()).isEqualTo("NOTHING_ESTIMABLE");
        assertThat(suggestion.missing()).extracting(QuoteShippingEstimateService.Missing::sku).containsExactly("CUP-A");
    }
}
