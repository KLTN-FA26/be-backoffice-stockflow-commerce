package com.stockflow.design.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.design.internal.domain.LibraryKind;
import com.stockflow.design.internal.domain.LibraryStatus;
import com.stockflow.design.internal.domain.TextTemplate;
import com.stockflow.design.internal.domain.TextTemplateRules;
import com.stockflow.design.internal.entity.DesignLibraryGroupJpaEntity;
import com.stockflow.design.internal.entity.DesignLibraryTextJpaEntity;
import com.stockflow.design.internal.repository.DesignLibraryGroupJpaRepository;
import com.stockflow.design.internal.repository.DesignLibraryTextJpaRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The design library's text templates (kltn-docs 12 §4.13 steps 48-49, BR-28): composed in the back office, shown,
 * hidden, deleted. A template is the original and a design holds a copy, so none of this looks at any design.
 */
@Service
@Transactional
public class DesignLibraryTextService {

    private final DesignLibraryTextJpaRepository texts;
    private final DesignLibraryGroupJpaRepository groups;

    DesignLibraryTextService(DesignLibraryTextJpaRepository texts, DesignLibraryGroupJpaRepository groups) {
        this.texts = texts;
        this.groups = groups;
    }

    /** The list's filters; each left out is null. */
    public record Filter(String q, UUID groupId, LibraryStatus status, Integer colourCount, String fontCode) {
    }

    /**
     * A template as it is answered.
     *
     * @param lastModifiedAt when it last changed, or was added
     */
    public record TextView(UUID id, UUID groupId, String groupName, int groupSortOrder, String name,
                           List<String> colours, List<TextTemplate.Part> parts, int colourCount,
                           List<String> fontCodes, LibraryStatus status, int sortOrder, long version,
                           Instant lastModifiedAt) {
    }

    @Transactional(readOnly = true)
    public Page<TextView> search(Filter filter, Pageable page) {
        return texts.search(filter.groupId(), filter.status(), filter.colourCount(), filter.fontCode(),
                LibraryNames.pattern(filter.q()), page).map(DesignLibraryTextService::view);
    }

    /** The shown templates in the studio's order, each with its group. */
    @Transactional(readOnly = true)
    public List<TextView> shown() {
        return texts.shown().stream().map(DesignLibraryTextService::view).toList();
    }

    /** @throws BusinessException {@code DESIGN_LIBRARY_ITEM_NOT_FOUND} */
    @Transactional(readOnly = true)
    public TextView get(UUID id) {
        return view(texts.findById(id).orElseThrow(DesignLibraryTextService::notFound));
    }

    /**
     * A new, hidden template.
     *
     * @throws BusinessException {@code VALIDATION_FAILED}, {@code DESIGN_LIBRARY_GROUP_NOT_FOUND},
     *         {@code DESIGN_LIBRARY_NAME_TAKEN}
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-library-text", resourceId = "#result?.id()")
    public TextView create(String name, UUID groupId, Integer sortOrder, TextTemplate template) {
        String wanted = free(name, LibraryNames.NOBODY);
        return save(new DesignLibraryTextJpaEntity(Identifiers.newId(), group(groupId), wanted,
                sortOrder == null ? 0 : sortOrder, checked(template)));
    }

    /**
     * @throws BusinessException {@code DESIGN_LIBRARY_ITEM_NOT_FOUND}, {@code OPTIMISTIC_LOCK}, and what
     *         {@link #create} refuses
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design-library-text", resourceId = "#id")
    public TextView update(UUID id, long version, String name, UUID groupId, Integer sortOrder,
                           TextTemplate template) {
        DesignLibraryTextJpaEntity text = locked(id, version);
        String wanted = free(name, id);
        text.update(group(groupId), wanted, sortOrder == null ? text.getSortOrder() : sortOrder, checked(template));
        return save(text);
    }

    @Auditable(action = AuditAction.UPDATE, resourceType = "design-library-text", resourceId = "#id")
    public TextView switchTo(UUID id, long version, LibraryStatus target) {
        DesignLibraryTextJpaEntity text = locked(id, version);
        text.setStatus(target);
        return save(text);
    }

    @Auditable(action = AuditAction.DELETE, resourceType = "design-library-text", resourceId = "#id")
    public void delete(UUID id, long version) {
        texts.delete(locked(id, version));
    }

    private static TextTemplate checked(TextTemplate sent) {
        var checked = TextTemplateRules.check(sent);
        if (checked.template() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Not a text template: " + checked.problems(),
                    checked.problems().stream().map(problem -> FieldError.localized(problem.field(),
                            problem.code().name(), problem.code().name(),
                            "refusal.designLibrary.text." + problem.code().name(), problem.args().toArray()))
                            .toList());
        }
        return checked.template();
    }

    private String free(String name, UUID excluding) {
        String wanted = LibraryNames.require(name, DesignLibraryItemService.MAX_NAME);
        if (texts.nameTaken(wanted, excluding)) {
            throw LibraryNames.taken(wanted);
        }
        return wanted;
    }

    private DesignLibraryGroupJpaEntity group(UUID id) {
        return LibraryNames.group(groups, id, LibraryKind.TEXT);
    }

    private DesignLibraryTextJpaEntity locked(UUID id, long version) {
        DesignLibraryTextJpaEntity text = texts.lockById(id).orElseThrow(DesignLibraryTextService::notFound);
        LibraryNames.requireVersion(text.getVersion(), version);
        return text;
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.DESIGN_LIBRARY_ITEM_NOT_FOUND);
    }

    private TextView save(DesignLibraryTextJpaEntity text) {
        return view(LibraryNames.unique("uk_design_library_text_name", text.getName(),
                () -> texts.saveAndFlush(text)));
    }

    private static TextView view(DesignLibraryTextJpaEntity text) {
        DesignLibraryGroupJpaEntity group = text.getGroup();
        return new TextView(text.getId(), group.getId(), group.getName(), group.getSortOrder(), text.getName(),
                text.getColours(), text.getParts(), text.getColourCount(), text.getFontCodes(), text.getStatus(),
                text.getSortOrder(), text.getVersion(),
                text.getLastModifiedAt() == null ? text.getCreatedAt() : text.getLastModifiedAt());
    }
}
