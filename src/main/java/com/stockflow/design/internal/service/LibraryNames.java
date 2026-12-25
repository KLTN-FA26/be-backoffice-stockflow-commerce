package com.stockflow.design.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.entity.DesignLibraryGroupJpaEntity;
import com.stockflow.design.internal.repository.DesignLibraryGroupJpaRepository;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataIntegrityViolationException;

/** What library items, text templates and groups share: a name's rules, the search by it, the group one is under. */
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

    /** @throws BusinessException {@code DESIGN_LIBRARY_GROUP_NOT_FOUND} on no group, or one of another kind */
    static DesignLibraryGroupJpaEntity group(DesignLibraryGroupJpaRepository groups, UUID id, LibraryKind kind) {
        return (id == null ? Optional.<DesignLibraryGroupJpaEntity>empty() : groups.findById(id))
                .filter(group -> group.getKind() == kind)
                .orElseThrow(() -> new BusinessException(ErrorCode.DESIGN_LIBRARY_GROUP_NOT_FOUND,
                        "No group " + id + " for " + kind, List.of(FieldError.localized("groupId", "No such group",
                                "NotFound", "refusal.designLibrary.group"))).localized("refusal.designLibrary.group"));
    }

    /** "Cà phê" → {@code %ca phe%}, folded as {@code public.unaccent} folds the stored name. */
    static String pattern(String q) {
        if (q == null || q.isBlank()) {
            return null;
        }
        String folded = Normalizer.normalize(q.strip().toLowerCase(Locale.ROOT), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replace('đ', 'd');
        return "%" + folded.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }
}
