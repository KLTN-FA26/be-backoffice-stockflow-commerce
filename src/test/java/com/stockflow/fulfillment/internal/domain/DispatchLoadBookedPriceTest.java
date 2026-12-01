package com.stockflow.fulfillment.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The price a load's vehicle was booked at (VC-11; HOP-DONG-API §1.9-§1.10, §2.3): recorded with the booking, replaced
 * when it is booked again, and taken off with it into the booking history on every path back to PLANNED
 * ({@code ck_dispatch_load_price_planned}).
 */
class DispatchLoadBookedPriceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");
    private static final UUID CARRIER = UUID.randomUUID();
    private static final UUID DISPATCHER = UUID.randomUUID();

    private static DispatchLoad planned() {
        return DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-20261201-0001", UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());
    }

    private static DispatchLoad.BookedPrice typed(String price, UUID review) {
        return new DispatchLoad.BookedPrice(new BigDecimal(price), null, FreightOverrunRule.PriceSource.DISPATCHER, NOW,
                new BigDecimal("1760000"), LoadFreightBudget.Status.FULL, new BigDecimal("10.00"), review);
    }

    @Test
    @DisplayName("a booking records its price; booked again it is replaced, and a change of price alone is a change")
    void recordedAndReplaced() {
        DispatchLoad load = planned();
        assertThat(load.book(CARRIER, "51C-1", "An", null, "WB-1", DISPATCHER, NOW, typed("1900000", null))).isTrue();
        assertThat(load.bookedPrice().price()).isEqualByComparingTo("1900000");
        assertThat(DispatchLoad.restore(load.snapshot()).bookedPrice()).isEqualTo(load.bookedPrice());

        assertThat(load.book(CARRIER, "51C-1", "An", null, "WB-1", DISPATCHER, NOW.plusSeconds(60),
                typed("1900000", null))).as("the same booking again").isFalse();
        UUID review = UUID.randomUUID();
        assertThat(load.book(CARRIER, "51C-1", "An", null, "WB-1", DISPATCHER, NOW, typed("2300000", review)))
                .isTrue();
        assertThat(load.bookedPrice().price()).isEqualByComparingTo("2300000");
        assertThat(load.bookedPrice().overrunReviewId()).isEqualTo(review);
    }

    @Test
    @DisplayName("cancelling the booking clears the price and keeps it in the booking's history")
    void cancelledBookingTakesThePriceAlong() {
        DispatchLoad load = planned();
        load.book(CARRIER, null, null, null, null, DISPATCHER, NOW, typed("1900000", null));

        assertThat(load.cancelBooking("Xe không tới", DISPATCHER, NOW)).isTrue();

        assertThat(load.status()).isEqualTo(LoadStatus.PLANNED);
        assertThat(load.bookedPrice()).isNull();
        assertThat(load.snapshot().bookedPrice()).isNull();
        assertThat(load.takeCancelledBookings()).singleElement()
                .satisfies(b -> assertThat(b.bookedPrice().price()).isEqualByComparingTo("1900000"));
    }

    @Test
    @DisplayName("the carrier cancelling its order, while booked or loading, clears the price too")
    void carrierCancelClearsThePrice() {
        DispatchLoad booked = planned();
        booked.book(CARRIER, null, null, null, "AHA-1", DISPATCHER, NOW, typed("1900000", null));
        booked.carrierCancelledBooking("The carrier cancelled order AHA-1", NOW);
        assertThat(booked.status()).isEqualTo(LoadStatus.PLANNED);
        assertThat(booked.bookedPrice()).isNull();

        DispatchLoad loading = planned();
        loading.book(CARRIER, null, null, null, "AHA-2", DISPATCHER, NOW, typed("1900000", null));
        loading.startLoading(DISPATCHER, NOW);
        loading.carrierCancelledBooking("The carrier cancelled order AHA-2", NOW);
        assertThat(loading.status()).isEqualTo(LoadStatus.PLANNED);
        assertThat(loading.bookedPrice()).isNull();
    }

    @Test
    @DisplayName("the value says what the CHECK says: VAT only with a carrier's estimate, a budget exactly when checked")
    void invariants() {
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(BigDecimal.TEN, BigDecimal.ONE,
                FreightOverrunRule.PriceSource.DISPATCHER, NOW, null, LoadFreightBudget.Status.NONE, BigDecimal.TEN,
                null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(BigDecimal.TEN, null,
                FreightOverrunRule.PriceSource.DISPATCHER, NOW, BigDecimal.ONE, LoadFreightBudget.Status.NONE,
                BigDecimal.TEN, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(new BigDecimal("-1"), null,
                FreightOverrunRule.PriceSource.DISPATCHER, NOW, null, LoadFreightBudget.Status.NONE, BigDecimal.TEN,
                null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new DispatchLoad.BookedPrice(new BigDecimal("1500000"), new BigDecimal("120000"),
                FreightOverrunRule.PriceSource.CARRIER_ESTIMATE, NOW, null, LoadFreightBudget.Status.NONE,
                BigDecimal.TEN, null).vat()).isEqualByComparingTo("120000");
    }

    @Test
    @DisplayName("review fix 2026-12-01: no price only as UNAVAILABLE, for a trip that is not checked, with no VAT and "
            + "no approval; UNAVAILABLE never carries a price")
    void unavailable() {
        DispatchLoad.BookedPrice none = new DispatchLoad.BookedPrice(null, null,
                FreightOverrunRule.PriceSource.UNAVAILABLE, NOW, null, LoadFreightBudget.Status.NONE, BigDecimal.TEN,
                null);
        assertThat(none.price()).isNull();
        assertThat(new DispatchLoad.BookedPrice(null, null, FreightOverrunRule.PriceSource.UNAVAILABLE, NOW,
                new BigDecimal("880000"), LoadFreightBudget.Status.PARTIAL, BigDecimal.TEN, null).freightBudget())
                .isEqualByComparingTo("880000");
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(null, null, FreightOverrunRule.PriceSource.DISPATCHER,
                NOW, null, LoadFreightBudget.Status.NONE, BigDecimal.TEN, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(BigDecimal.TEN, null,
                FreightOverrunRule.PriceSource.UNAVAILABLE, NOW, null, LoadFreightBudget.Status.NONE, BigDecimal.TEN,
                null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(null, null, FreightOverrunRule.PriceSource.UNAVAILABLE,
                NOW, new BigDecimal("1760000"), LoadFreightBudget.Status.FULL, BigDecimal.TEN, null))
                .as("a checked trip is never booked unpriced").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(null, null, FreightOverrunRule.PriceSource.UNAVAILABLE,
                NOW, null, LoadFreightBudget.Status.NONE, BigDecimal.TEN, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);

        DispatchLoad load = planned();
        assertThat(load.book(CARRIER, null, null, null, "AHA-9", DISPATCHER, NOW, none)).isTrue();
        assertThat(DispatchLoad.restore(load.snapshot()).bookedPrice()).isEqualTo(none);
        assertThat(load.book(CARRIER, null, null, null, "AHA-9", DISPATCHER, NOW.plusSeconds(5),
                new DispatchLoad.BookedPrice(null, null, FreightOverrunRule.PriceSource.UNAVAILABLE, NOW.plusSeconds(5),
                        null, LoadFreightBudget.Status.NONE, new BigDecimal("10.00"), null)))
                .as("the same unpriced booking again").isFalse();
    }

    @Test
    @DisplayName("review fix 2026-12-01: the same price read back with four decimals (NUMERIC(19,4)) is the same booking "
            + "- amounts compared by value, not by scale")
    void samePriceIgnoresScale() {
        DispatchLoad.BookedPrice fresh = new DispatchLoad.BookedPrice(new BigDecimal("1500000"),
                new BigDecimal("120000"), FreightOverrunRule.PriceSource.CARRIER_ESTIMATE, NOW,
                new BigDecimal("1760000"), LoadFreightBudget.Status.FULL, new BigDecimal("10"), null);
        DispatchLoad.BookedPrice reloaded = new DispatchLoad.BookedPrice(new BigDecimal("1500000.0000"),
                new BigDecimal("120000.0000"), FreightOverrunRule.PriceSource.CARRIER_ESTIMATE, NOW.plusSeconds(1),
                new BigDecimal("1760000.0000"), LoadFreightBudget.Status.FULL, new BigDecimal("10.00"), null);
        assertThat(DispatchLoad.samePrice(fresh, reloaded)).isTrue();
        assertThat(DispatchLoad.samePrice(fresh, new DispatchLoad.BookedPrice(new BigDecimal("1500000"),
                new BigDecimal("120000"), FreightOverrunRule.PriceSource.CARRIER_ESTIMATE, NOW,
                new BigDecimal("1760001"), LoadFreightBudget.Status.FULL, new BigDecimal("10"), null))).isFalse();
        assertThat(DispatchLoad.samePrice(fresh, null)).isFalse();
        assertThat(DispatchLoad.samePrice(null, null)).isTrue();
    }

    @Test
    @DisplayName("a load that cannot be booked says so before its price is looked at")
    void requireBookable() {
        DispatchLoad load = planned();
        load.book(CARRIER, null, null, null, null, DISPATCHER, NOW, null);
        assertThatThrownBy(() -> load.requireBookable(UUID.randomUUID()))
                .hasMessageContaining("another carrier");
        load.startLoading(DISPATCHER, NOW);
        assertThatThrownBy(() -> load.requireBookable(CARRIER)).hasMessageContaining("before loading starts");
    }
}
