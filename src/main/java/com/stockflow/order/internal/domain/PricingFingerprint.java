package com.stockflow.order.internal.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What prices a pricing request, as one sha-256 (D13; {@code pricing_request.fingerprint}): its lines (SKU, cartons,
 * cartons per batch) sorted by SKU, its batch count, its delivery address as the freight reads it, its warehouse and
 * the producer of each SKU. Two requests of one customer with the same fingerprint cost the same, so the later reuses
 * the earlier's sheets instead of asking the Accountant again. Pure; deterministic across runs and JVMs (UTF-8, no
 * hash map order, no locale).
 */
public final class PricingFingerprint {

    private PricingFingerprint() {
    }

    /**
     * The fingerprint of {@code lines} routed from {@code warehouseId} with {@code producerByLine} (line id to producer),
     * delivered to {@code address} in {@code batchCount} batches, as 64 lower-case hex digits.
     *
     * @throws IllegalArgumentException a line without a producer
     */
    public static String of(List<PricingRequestLine> lines, int batchCount, PricingDeliveryAddress address,
                            UUID warehouseId, Map<UUID, UUID> producerByLine) {
        StringBuilder text = new StringBuilder("v1\n");
        text.append("batches=").append(batchCount).append('\n');
        text.append("address=").append(address.fingerprintPart()).append('\n');
        text.append("warehouse=").append(warehouseId).append('\n');
        lines.stream().sorted(Comparator.comparing(PricingRequestLine::sku)).forEach(line -> {
            UUID producer = producerByLine.get(line.id());
            if (producer == null) {
                throw new IllegalArgumentException("line " + line.lineNo() + " has no producer");
            }
            text.append("line=").append(line.fingerprintPart()).append('|').append(producer).append('\n');
        });
        return sha256(text.toString());
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JVM has SHA-256", e);
        }
    }
}
