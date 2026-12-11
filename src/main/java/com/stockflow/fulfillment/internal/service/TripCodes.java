package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.TripCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * Where a trip's code comes from (kltn-docs 09 §4.1, §4.4, BR-24; XR-2, 10/12/2026; the layout of owner decisions
 * NC-2, NC-2c). The code is the system's, made for each vehicle when its load plan is confirmed - and for the trip
 * that replaces one called off under control:
 * {@code <company>-<warehouse prefix>-<YYMMDD>-<3-digit sequence>-<check digit>}, see {@link TripCode}. Nobody types it.
 * Runs in its caller's transaction, under the plan's row lock the caller holds; {@code uk_dispatch_load_code} stays
 * as the last word.
 *
 * <p><b>The sequence.</b> {@link #issue} upserts the counter row of the warehouse and day
 * ({@code fulfillment.trip_code_counter}: {@code INSERT ... ON CONFLICT DO UPDATE ... RETURNING}), which locks it until
 * the confirmation's transaction ends: two confirmations of one warehouse on one day queue up and get 1, 2, 3 ...; one
 * that rolls back gives its numbers back; other warehouses or days do not wait. It is the last lock taken. Never
 * {@code max() + 1}: that reads what two transactions cannot yet see. The waybill numbers of before were drawn from the
 * same counter, so a trip code never repeats one of them.</p>
 */
@Component
class TripCodes {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final jakarta.persistence.EntityManager entityManager;
    private final String companyCode;

    TripCodes(jakarta.persistence.EntityManager entityManager,
              @Value("${stockflow.fulfillment.trip-code.company-code:${stockflow.fulfillment.waybill.company-code:SFC}}")
              String companyCode) {
        this.entityManager = entityManager;
        if (companyCode == null || !companyCode.strip().matches("[A-Za-z0-9]{1,10}")) {
            throw new IllegalArgumentException(
                    "stockflow.fulfillment.trip-code.company-code must be 1-10 letters or digits");
        }
        this.companyCode = companyCode.strip().toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * The next trip code of a warehouse: its day is the day of {@code at} in Vietnam.
     *
     * @param warehousePrefix the warehouse's prefix, the "warehouse code" of the trip code
     */
    String issue(UUID warehouseId, String warehousePrefix, Instant at) {
        LocalDate day = at.atZone(BUSINESS_ZONE).toLocalDate();
        Number sequence = (Number) entityManager.createNativeQuery(
                        "INSERT INTO fulfillment.trip_code_counter (warehouse_id, day, last_seq) "
                                + "VALUES (:warehouse, :day, 1) "
                                + "ON CONFLICT (warehouse_id, day) DO UPDATE "
                                + "SET last_seq = fulfillment.trip_code_counter.last_seq + 1 "
                                + "RETURNING last_seq")
                .setParameter("warehouse", warehouseId)
                .setParameter("day", day)
                .getSingleResult();
        return TripCode.make(companyCode, warehousePrefix, day, sequence.intValue());
    }

    /**
     * A trip code typed or scanned (the loads' search, "Thử quét"): when it is laid out as a code the system makes, its
     * check digit must be right (09 §4.4). A waybill number of before in the same layout is held to the same rule; a code
     * of the old kind ({@code LD-...}) has no check digit and is let through.
     *
     * @throws BusinessException 400 {@code WAYBILL_CHECK_DIGIT_INVALID} (the code kept from the waybill numbers, so the
     *         clients that know it keep working) for a system-shaped code with a wrong digit
     */
    static void requireCheckDigit(String typed) {
        if (TripCode.hasShape(typed) && !TripCode.isValid(typed)) {
            throw new BusinessException(ErrorCode.WAYBILL_CHECK_DIGIT_INVALID,
                    "The trip code %s is mistyped or misread: its check digit does not match"
                            .formatted(typed.strip()),
                    List.of(com.stockflow.common.api.FieldError.of("code", "its check digit does not match")));
        }
    }
}
