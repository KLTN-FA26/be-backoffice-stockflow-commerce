package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.fulfillment.internal.domain.WaybillNumber;
import com.stockflow.fulfillment.internal.entity.WaybillChangeJpaEntity;
import com.stockflow.fulfillment.internal.repository.WaybillChangeJpaRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Where a load's waybill number comes from and how its history is kept (kltn-docs 09 §4.4, BR-23, BR-24; owner decisions
 * NC-2, NC-2b, NC-2c, 04/12/2026). The number is the system's, made when the vehicle is booked:
 * {@code <company>-<warehouse prefix>-<YYMMDD>-<3-digit sequence>-<check digit>}, see {@link WaybillNumber}. Nobody
 * types it, so there is nothing to check for a duplicate by hand: the sequence is one counter row per warehouse and
 * day, and {@code uk_dispatch_load_waybill} stays as the last word. Runs in its caller's transaction, under the load's
 * row lock the caller holds.
 *
 * <p><b>The sequence.</b> {@link #issue} upserts the counter row ({@code INSERT ... ON CONFLICT DO UPDATE ...
 * RETURNING}), which locks it until the booking's transaction ends: two bookings of one warehouse on one day queue up
 * and get 1, 2, 3 ...; a booking that rolls back gives its number back; bookings of other warehouses or days do not
 * wait for it. It is the last lock the booking takes, after the load's. Never {@code max() + 1}: that reads what two
 * transactions cannot yet see.</p>
 */
@Component
class Waybills {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final WaybillChangeJpaRepository changes;
    private final jakarta.persistence.EntityManager entityManager;
    private final String companyCode;

    Waybills(WaybillChangeJpaRepository changes, jakarta.persistence.EntityManager entityManager,
             @Value("${stockflow.fulfillment.waybill.company-code:SFC}") String companyCode) {
        this.changes = changes;
        this.entityManager = entityManager;
        if (companyCode == null || !companyCode.strip().matches("[A-Za-z0-9]{1,10}")) {
            throw new IllegalArgumentException(
                    "stockflow.fulfillment.waybill.company-code must be 1-10 letters or digits");
        }
        this.companyCode = companyCode.strip().toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * The next waybill number of a warehouse: its day is the day of {@code at} in Vietnam.
     *
     * @param warehousePrefix the warehouse's prefix, the "warehouse code" of the number
     */
    String issue(UUID warehouseId, String warehousePrefix, Instant at) {
        LocalDate day = at.atZone(BUSINESS_ZONE).toLocalDate();
        Number sequence = (Number) entityManager.createNativeQuery(
                        "INSERT INTO fulfillment.waybill_counter (warehouse_id, day, last_seq) "
                                + "VALUES (:warehouse, :day, 1) "
                                + "ON CONFLICT (warehouse_id, day) DO UPDATE "
                                + "SET last_seq = fulfillment.waybill_counter.last_seq + 1 "
                                + "RETURNING last_seq")
                .setParameter("warehouse", warehouseId)
                .setParameter("day", day)
                .getSingleResult();
        return WaybillNumber.make(companyCode, warehousePrefix, day, sequence.intValue());
    }

    /**
     * Saves through {@code save}; a number somehow given to two loads meets {@code uk_dispatch_load_waybill}: that is
     * 409 {@code WAYBILL_DUPLICATE}, not an integrity error.
     */
    <T> T saving(Supplier<T> save) {
        try {
            return save.get();
        } catch (DataIntegrityViolationException raced) {
            String message = raced.getMostSpecificCause().getMessage();
            if (message != null && message.contains("\"uk_dispatch_load_waybill\"")) {
                throw new BusinessException(ErrorCode.WAYBILL_DUPLICATE,
                        "Another load took the waybill number meanwhile");
            }
            throw raced;
        }
    }

    /**
     * A waybill number typed or scanned (a search, a scan): when it is laid out as a number the system makes, its check
     * digit must be right. A number of the old kind (before the system made them) has no check digit and is let through.
     *
     * @throws BusinessException 400 {@code WAYBILL_CHECK_DIGIT_INVALID} for a system-shaped number with a wrong digit
     */
    static void requireCheckDigit(String typed) {
        if (WaybillNumber.hasShape(typed) && !WaybillNumber.isValid(typed)) {
            throw new BusinessException(ErrorCode.WAYBILL_CHECK_DIGIT_INVALID,
                    "The waybill number %s is mistyped or misread: its check digit does not match"
                            .formatted(typed.strip()),
                    List.of(com.stockflow.common.api.FieldError.of("waybillNo", "its check digit does not match")));
        }
    }

    /** Writes the change to the history when the number changed; the same number again writes nothing. */
    void record(UUID loadId, String before, String after, WaybillSource source, UUID by, Instant at, String reason) {
        if (Objects.equals(before, after)) {
            return;
        }
        String why = reason == null || reason.isBlank() ? null : reason.strip();
        changes.saveAndFlush(new WaybillChangeJpaEntity(Identifiers.newId(), loadId, before, after, source.name(),
                Objects.requireNonNull(by, "who changed it"), at,
                why == null ? null : why.length() <= 500 ? why : why.substring(0, 497) + "..."));
    }
}
