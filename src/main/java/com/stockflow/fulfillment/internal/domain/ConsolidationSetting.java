package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.util.List;
import java.util.Optional;

/**
 * The consolidation switch (VC-13; HOP-DONG-API §1.11): whether one load plan may carry the goods of several customers
 * or several addresses. Off by default - "một chuyến, một khách, một địa chỉ" - and kept by the System Admin, who can
 * switch it on again if the committee asks for combined trips; the combining code and the multi-stop booking stay as
 * they are. Each plan snapshots the value it was created under, so a switch never changes a plan already made.
 *
 * <p>Every switch is logged; {@link #change} answers the fact to log, or nothing when the value does not move, because
 * a log of saves that changed nothing would bury the real switches.</p>
 */
public record ConsolidationSetting(boolean consolidationAllowed) {

    /** A note longer than this is refused ({@code consolidation_setting_change.note}). */
    public static final int NOTE_MAX = 500;

    /**
     * One switch as the log keeps it.
     *
     * @param note why, trimmed; null when none was given
     */
    public record Change(boolean before, boolean after, String note) {
    }

    /**
     * The switch to {@code allowed}, or empty when it already stands there.
     *
     * @param note why, optional; blank counts as none
     * @throws BusinessException {@code VALIDATION_FAILED} for a note above {@value #NOTE_MAX} characters
     */
    public Optional<Change> change(boolean allowed, String note) {
        String why = note == null || note.isBlank() ? null : note.strip();
        if (why != null && why.length() > NOTE_MAX) {
            String message = "A note is at most " + NOTE_MAX + " characters";
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, message,
                    List.of(FieldError.localized("note", message, "Size", "refusal.setting.noteTooLong", NOTE_MAX)))
                    .localized("refusal.setting.noteTooLong", NOTE_MAX);
        }
        return allowed == consolidationAllowed ? Optional.empty()
                : Optional.of(new Change(consolidationAllowed, allowed, why));
    }
}
