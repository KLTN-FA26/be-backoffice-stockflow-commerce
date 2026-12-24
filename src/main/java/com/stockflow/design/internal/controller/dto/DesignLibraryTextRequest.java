package com.stockflow.design.internal.controller.dto;

import com.stockflow.design.internal.domain.TextTemplate;
import java.util.List;
import java.util.UUID;

/** A text template's form; {@code version} only on a change. */
public record DesignLibraryTextRequest(String name, UUID groupId, Integer sortOrder, List<String> colours,
                                       List<TextTemplate.Part> parts, Long version) {

    public TextTemplate template() {
        return new TextTemplate(colours, parts);
    }
}
