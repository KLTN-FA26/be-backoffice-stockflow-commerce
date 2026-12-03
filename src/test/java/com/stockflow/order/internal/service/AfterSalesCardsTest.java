package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The production progress card's milestones (CHAT-HOP-DONG D11.4): what the customer is told of a production order,
 * from its status and what arrived - never its producer or cost.
 */
class AfterSalesCardsTest {

    @ParameterizedTest(name = "{0} with {1}/10 cartons arrived: {2}")
    @DisplayName("the customer's stage of a production order")
    @CsvSource({
            "SENT, 0, ORDERED",
            "ACCEPTED, 0, ORDERED",
            "SAMPLE_PENDING, 0, SAMPLE_PENDING",
            "IN_PRODUCTION, 0, PRINTING",
            "IN_PRODUCTION, 4, PARTLY_ARRIVED",
            "PARTIALLY_RECEIVED, 4, PARTLY_ARRIVED",
            "RECEIVED, 10, ARRIVED",
            "CLOSED, 10, ARRIVED",
            "CLOSED, 6, STOPPED",
            "CANCELLED, 0, STOPPED"})
    void stage(ProductionOrderStatus status, int received, String stage) {
        ProductionOrder production = mock(ProductionOrder.class);
        when(production.status()).thenReturn(status);
        assertThat(ProductionProgressCardsAdapter.stage(production, 10, received)).isEqualTo(stage);
    }
}
