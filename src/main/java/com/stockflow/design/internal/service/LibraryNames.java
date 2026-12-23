package com.stockflow.design.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataIntegrityViolationException;

/** What a library item's name and a group's share: trimmed, bounded, and once per kind whatever its case. */
final class LibraryNames {

    /** Stands for "no row to leave out" in a name check. */
    static final UUID NOBODY = new UUID(0L, 0L);

    private LibraryNames() {
    }

    /** @throws BusinessException {@code VALIDATION_FAILED} on field {@code name} */
    static String require(String name, int max) {
        String trimmed = name == null ? "" : name.strip();
        if (trimmed.isEmpty() || trimmed.length() > max) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A name of 1 to " + max + " characters is needed",
                    List.of(FieldError.localized("name", "A name of 1 to " + max + " characters is needed", "Size",
                            "refusal.designLibrary.name", max))).localized("refusal.designLibrary.name", max);
        }
        return trimmed;
    }

    static BusinessException taken(String name) {
        return new BusinessException(ErrorCode.DESIGN_LIBRARY_NAME_TAKEN, "The name " + name + " is taken",
                List.of(FieldError.localized("name", "The name " + name + " is taken", "Taken",
                        "refusal.designLibrary.nameTaken", name))).localized("refusal.designLibrary.nameTaken", name);
    }

    /** {@code write}, its unique-name violation answered as {@link #taken}: another request won the race. */
    static <T> T unique(String constraint, String name, Supplier<T> write) {
        try {
            return write.get();
        } catch (DataIntegrityViolationException ex) {
            String message = ex.getMostSpecificCause().getMessage();
            if (message != null && message.contains("\"" + constraint + "\"")) {
                throw taken(name);
            }
            throw ex;
        }
    }

    static void requireVersion(long stored, long read) {
        if (stored != read) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Changed meanwhile (version %d, action based on %d)".formatted(stored, read));
        }
    }
}
