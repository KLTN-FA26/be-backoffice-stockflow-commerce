package com.stockflow.invoicing.internal.service;

import com.stockflow.contracts.ShipmentDeliveredWithExceptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * P5: a shipment delivered with exceptions is heard here and deliberately does nothing yet - the draft invoice by the cartons received is
 * P6's (same merge). The listener holds no collaborator it could act through; P6 replaces this test.
 */
class ShipmentDeliveredWithExceptionsListenerTest {

    @Test
    @DisplayName("P6: heard, logged, nothing done (no amount is guessed)")
    void doesNothingYet() {
        ShipmentDeliveredWithExceptionsListener listener = new ShipmentDeliveredWithExceptionsListener();
        ShipmentDeliveredWithExceptions event = new ShipmentDeliveredWithExceptions(UUID.randomUUID(),
                UUID.randomUUID(), "SO-1", UUID.randomUUID(), UUID.randomUUID(), "SO-1-S1", UUID.randomUUID(),
                LocalDate.of(2026, 12, 12), 8, 1, 1, List.of(new ShipmentDeliveredWithExceptions.Line(UUID.randomUUID(),
                "CUP-12OZ", 8, 1, 1, Map.of("WET", 1))), UUID.randomUUID(), Instant.parse("2026-12-12T03:00:00Z"));
        assertThatCode(() -> listener.on(event)).doesNotThrowAnyException();
        assertThat(Arrays.stream(ShipmentDeliveredWithExceptionsListener.class.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()))).as("no collaborator to act through").isEmpty();
    }
}
