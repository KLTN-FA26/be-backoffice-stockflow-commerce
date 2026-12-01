package com.stockflow.fulfillment.internal.controller.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The bodies of the freight overrun review endpoints (VC-12; HOP-DONG-API F5-F8). */
public final class FreightOverrunReviewRequests {

    private FreightOverrunReviewRequests() {
    }

    /**
     * F5: asks to book at a price that needs the Sales Manager.
     *
     * @param requestId       the client's id of the request; the same id again answers the same review
     * @param agreedPrice     a carrier booked by hand: the price agreed with it, whole VND excluding VAT (required); an
     *                        API carrier: refused - its estimate of the planned vehicle is taken, with {@code pickupAt}
     *                        and {@code stopShipmentIds} as the booking would send them
     * @param note            why the price is worth it, 1..500
     */
    public record Request(@NotNull UUID requestId, @NotNull UUID carrierId,
                          @DecimalMin("0") @Digits(integer = 13, fraction = 0) BigDecimal agreedPrice,
                          Instant pickupAt, @Size(max = 200) List<@NotNull UUID> stopShipmentIds,
                          @NotBlank @Size(max = 500) String note) { }

    /** F6: the version read, and an optional note. */
    public record Approval(@NotNull Long version, @Size(max = 500) String note) { }

    /** F7: the version read, and the reason the dispatcher is told. */
    public record Rejection(@NotNull Long version, @NotBlank @Size(max = 500) String reason) { }

    /** F8: the version read. */
    public record Withdrawal(@NotNull Long version) { }
}
