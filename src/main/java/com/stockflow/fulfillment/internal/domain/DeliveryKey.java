package com.stockflow.fulfillment.internal.domain;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Where a shipment goes, as the consolidation switch compares it (VC-13; HOP-DONG-API §1.11, O-15): with the switch off
 * a load plan carries one customer's goods to one address, so two shipments may share a plan only when their keys are
 * equal. The key is the customer and the address of the order's shipping address snapshot - ward code, province code
 * and the two street lines, trimmed, inner whitespace collapsed and lower-cased, so "12  Lê Lợi " and "12 lê lợi" are one
 * address. The recipient, the phone and the map point are not part of it: the same door with another contact is the
 * same trip.
 *
 * <p>Pure Java; {@link #value()} is what the candidates carry to the form ({@code deliveryKey}), so the screen greys
 * out other keys with the very string the backend compares.</p>
 *
 * @param value {@code customerId|wardCode|provinceCode|line1|line2}, normalised
 */
public record DeliveryKey(String value) {

    public DeliveryKey {
        Objects.requireNonNull(value, "value");
    }

    /**
     * The key of a shipment of {@code customerId}'s order going to that address. A null part counts as empty (an order
     * converted with no ward on its address still has a key: the other parts tell it apart).
     */
    public static DeliveryKey of(UUID customerId, String wardCode, String provinceCode, String line1, String line2) {
        return new DeliveryKey(Stream.of(customerId == null ? "" : customerId.toString(), norm(wardCode),
                norm(provinceCode), norm(line1), norm(line2)).collect(Collectors.joining("|")));
    }

    /** {@code line1, line2, ward, province}, the parts present - what a person reads next to the key. */
    public static String addressLine(String line1, String line2, String wardName, String provinceName) {
        String line = Stream.of(line1, line2, wardName, provinceName).filter(p -> p != null && !p.isBlank())
                .map(String::strip).collect(Collectors.joining(", "));
        return line.isEmpty() ? null : line;
    }

    static String norm(String part) {
        return part == null ? "" : part.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
