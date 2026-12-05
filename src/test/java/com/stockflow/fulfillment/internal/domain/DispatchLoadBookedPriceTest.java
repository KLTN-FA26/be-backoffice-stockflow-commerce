package com.stockflow.fulfillment.internal.domain;

import com.stockflow.support.Bookings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The price a load's vehicle was agreed at (VC-11): recorded with the booking, replaced when it is booked again, and
 * taken off with it into the booking history on every path back to PLANNED ({@code ck_dispatch_load_price_planned}).
 * The price is what the dispatcher typed: there is no carrier estimate, VAT, budget or approval beside it (decision
 * 2026-12-02).
 */
class DispatchLoadBookedPriceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");
    private static final UUID CARRIER = UUID.randomUUID();
    private static final UUID DISPATCHER = UUID.randomUUID();

    private static DispatchLoad planned() {
        return DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-20261201-0001", UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());
    }

    private static DispatchLoad.BookedPrice typed(String price) {
        return new DispatchLoad.BookedPrice(new BigDecimal(price), NOW);
    }

    @Test
    @DisplayName("a booking records its price; booked again it is replaced, and a change of price alone is a change")
    void recordedAndReplaced() {
        DispatchLoad load = planned();
        assertThat(Bookings.book(load, "51C-1", "An", null, "WB-1", DISPATCHER, NOW, typed("1900000"))).isTrue();
        assertThat(load.bookedPrice().price()).isEqualByComparingTo("1900000");
        assertThat(DispatchLoad.restore(load.snapshot()).bookedPrice()).isEqualTo(load.bookedPrice());

        assertThat(Bookings.book(load, "51C-1", "An", null, "WB-1", DISPATCHER, NOW.plusSeconds(60),
                typed("1900000"))).as("the same booking again").isFalse();
        assertThat(Bookings.book(load, "51C-1", "An", null, "WB-1", DISPATCHER, NOW, typed("2300000"))).isTrue();
        assertThat(load.bookedPrice().price()).isEqualByComparingTo("2300000");
    }

    @Test
    @DisplayName("cancelling the booking clears the price and keeps it in the booking's history")
    void cancelledBookingTakesThePriceAlong() {
        DispatchLoad load = planned();
        Bookings.book(load, null, null, null, null, DISPATCHER, NOW, typed("1900000"));

        assertThat(load.cancelBooking("Xe không tới", DISPATCHER, NOW)).isTrue();

        assertThat(load.status()).isEqualTo(LoadStatus.PLANNED);
        assertThat(load.bookedPrice()).isNull();
        assertThat(load.snapshot().bookedPrice()).isNull();
        assertThat(load.takeCancelledBookings()).singleElement()
                .satisfies(b -> assertThat(b.bookedPrice().price()).isEqualByComparingTo("1900000"));
    }

    @Test
    @DisplayName("the value says what the CHECK says: a price is present and not negative")
    void invariants() {
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(new BigDecimal("-1"), NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(null, NOW)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new DispatchLoad.BookedPrice(BigDecimal.TEN, null))
                .isInstanceOf(NullPointerException.class);
        assertThat(new DispatchLoad.BookedPrice(BigDecimal.ZERO, NOW).price()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("review fix 2026-12-01: the same price read back with four decimals (NUMERIC(19,4)) is the same booking "
            + "- amounts compared by value, not by scale")
    void samePriceIgnoresScale() {
        DispatchLoad.BookedPrice fresh = new DispatchLoad.BookedPrice(new BigDecimal("1500000"), NOW);
        DispatchLoad.BookedPrice reloaded = new DispatchLoad.BookedPrice(new BigDecimal("1500000.0000"),
                NOW.plusSeconds(1));
        assertThat(DispatchLoad.samePrice(fresh, reloaded)).isTrue();
        assertThat(DispatchLoad.samePrice(fresh, new DispatchLoad.BookedPrice(new BigDecimal("1500001"), NOW)))
                .isFalse();
        assertThat(DispatchLoad.samePrice(fresh, null)).isFalse();
        assertThat(DispatchLoad.samePrice(null, null)).isTrue();
    }

    @Test
    @DisplayName("a load that cannot be booked says so before its price is looked at")
    void requireBookable() {
        DispatchLoad load = planned();
        Bookings.book(load, null, null, null, null, DISPATCHER, NOW, null);
        assertThatCode(load::requireBookable).doesNotThrowAnyException();
        load.startLoading(DISPATCHER, NOW);
        assertThatThrownBy(load::requireBookable).hasMessageContaining("before loading starts");
    }
}
