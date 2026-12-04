package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One reason a draft contract may not be sent now (kltn-docs 14 §4.3 step 13; plan 2 of 2026-12-04, section A), and the
 * refusal sending would answer with. The checks of a send are written once, as a list of these: sending throws the
 * first one's refusal ({@link #throwFirst}), and the back office reads the whole list beforehand to say what is missing
 * and where - so the two cannot drift apart. Several blockers may share one refusal: a schedule refused for two batches
 * is one {@code DELIVERY_SCHEDULE_INVALID} naming both fields, read as one blocker per field.
 *
 * @param code             what is missing, stable across languages: {@code NOT_DRAFT}, {@code WINDOW_MISSING}, ...
 * @param field            the draft's field at fault as the edit's {@code fieldErrors} name it
 *                         ({@code deliverySchedule[1].windowStart}, {@code paymentPlan}); null when no field is
 * @param params           what the reason is about ({@code batch}, {@code quoteNumber}, ...); empty when nothing
 * @param messageKey       the bundle key of the sentence people read; null leaves the refusal's English message
 * @param messageArguments what {@code messageKey} is filled with
 * @param refusal          what sending throws for it
 */
public record SendBlocker(String code, String field, Map<String, Object> params, String messageKey,
                          List<Object> messageArguments, BusinessException refusal) {

    public SendBlocker {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(refusal, "refusal");
        params = params == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(params));
        messageArguments = messageArguments == null ? List.of()
                : Collections.unmodifiableList(new ArrayList<>(messageArguments));
    }

    /** A blocker the refusal says whole: its message, its details, no field. */
    public static SendBlocker of(String code, BusinessException refusal) {
        return new SendBlocker(code, null, refusal.details(), refusal.messageKey(),
                Arrays.asList(refusal.messageArguments()), refusal);
    }

    /** A blocker of one field the refusal names, read with that field's own message. */
    public static SendBlocker ofField(String code, FieldError field, Map<String, Object> params,
                                      BusinessException refusal) {
        return new SendBlocker(code, field.field(), params, field.messageKey(), field.messageArguments(), refusal);
    }

    /** The English sentence to fall back on when the bundle has no {@link #messageKey}. */
    public String fallback() {
        return refusal.getMessage();
    }

    /**
     * What sending refuses with: the first blocker's refusal, the checks being listed in the order sending asks them.
     *
     * @throws BusinessException the first blocker's refusal; nothing when there is none
     */
    public static void throwFirst(List<SendBlocker> blockers) {
        if (!blockers.isEmpty()) {
            throw blockers.getFirst().refusal();
        }
    }
}
