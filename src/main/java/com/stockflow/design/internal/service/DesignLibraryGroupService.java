package com.stockflow.design.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.entity.DesignLibraryGroupJpaEntity;
import com.stockflow.design.internal.repository.DesignLibraryGroupJpaRepository;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The groups library items are listed under (kltn-docs 12 §4.13 step 43): added, renamed and ordered. */
@Service
public class DesignLibraryGroupService {

    static final int MAX_NAME = 60;

    private final DesignLibraryGroupJpaRepository groups;

    DesignLibraryGroupService(DesignLibraryGroupJpaRepository groups) {
        this.groups = groups;
    }

    /** @param itemCount the items under it, hidden ones included */
    public record GroupView(UUID id, LibraryKind kind, String name, int sortOrder, long itemCount, long version) {
    }

    @Transactional(readOnly = true)
    public List<GroupView> list(LibraryKind kind) {
        Map<UUID, Long> counts = counts(kind);
        return groups.inOrder(kind).stream().map(group -> view(group, counts)).toList();
    }

    /** @throws BusinessException {@code VALIDATION_FAILED}; {@code DESIGN_LIBRARY_NAME_TAKEN} */
    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "design-library-group", resourceId = "#result?.id()")
    public GroupView create(LibraryKind kind, String name, Integer sortOrder) {
        String wanted = LibraryNames.require(name, MAX_NAME);
        requireFree(kind, wanted, LibraryNames.NOBODY);
        var group = new DesignLibraryGroupJpaEntity(Identifiers.newId(), kind, wanted,
                sortOrder == null ? 0 : sortOrder);
        return view(save(group), Map.of());
    }

    /**
     * @throws BusinessException {@code DESIGN_LIBRARY_GROUP_NOT_FOUND}; {@code OPTIMISTIC_LOCK};
     *         {@code VALIDATION_FAILED}; {@code DESIGN_LIBRARY_NAME_TAKEN}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "design-library-group", resourceId = "#id")
    public GroupView update(UUID id, long version, String name, Integer sortOrder) {
        DesignLibraryGroupJpaEntity group = groups.lockById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.DESIGN_LIBRARY_GROUP_NOT_FOUND));
        LibraryNames.requireVersion(group.getVersion(), version);
        String wanted = LibraryNames.require(name, MAX_NAME);
        requireFree(group.getKind(), wanted, id);
        group.update(wanted, sortOrder == null ? group.getSortOrder() : sortOrder);
        return view(save(group), counts(group.getKind()));
    }

    private DesignLibraryGroupJpaEntity save(DesignLibraryGroupJpaEntity group) {
        return LibraryNames.unique("uk_design_library_group_name", group.getName(), () -> groups.saveAndFlush(group));
    }

    private void requireFree(LibraryKind kind, String name, UUID excluding) {
        if (groups.nameTaken(kind, name, excluding)) {
            throw LibraryNames.taken(name);
        }
    }

    private Map<UUID, Long> counts(LibraryKind kind) {
        Map<UUID, Long> counts = new HashMap<>();
        for (Object[] row : kind.isDrawn() ? groups.itemCounts(kind) : groups.textCounts()) {
            counts.put((UUID) row[0], (Long) row[1]);
        }
        return counts;
    }

    private static GroupView view(DesignLibraryGroupJpaEntity group, Map<UUID, Long> counts) {
        return new GroupView(group.getId(), group.getKind(), group.getName(), group.getSortOrder(),
                counts.getOrDefault(group.getId(), 0L), group.getVersion());
    }
}
