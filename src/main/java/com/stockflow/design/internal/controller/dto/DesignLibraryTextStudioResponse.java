package com.stockflow.design.internal.controller.dto;

import com.stockflow.design.internal.domain.TextTemplate;
import java.util.List;
import java.util.UUID;

/** The shown text templates for the studio, in its order, under the groups that hold at least one of them. */
public record DesignLibraryTextStudioResponse(List<DesignLibraryStudioResponse.Group> groups, List<Item> items) {

    /** @param colours the colour slot {@code i} of the parts was composed in */
    public record Item(UUID id, UUID groupId, String name, List<String> colours, List<TextTemplate.Part> parts) {
    }
}
