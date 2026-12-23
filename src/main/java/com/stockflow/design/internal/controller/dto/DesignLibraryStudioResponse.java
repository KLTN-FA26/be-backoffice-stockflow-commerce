package com.stockflow.design.internal.controller.dto;

import com.stockflow.design.internal.domain.LibraryDrawing;
import java.util.List;
import java.util.UUID;

/** The shown items of a kind for the studio, in its order, under the groups that hold at least one of them. */
public record DesignLibraryStudioResponse(List<Group> groups, List<Item> items) {

    public record Group(UUID id, String name, int sortOrder) {
    }

    /**
     * @param key     what a design names the copy it keeps of this drawing by
     * @param colours the colour slot {@code i} was drawn in
     */
    public record Item(UUID id, UUID groupId, String name, String key, List<String> colours, double width,
                       double height, List<LibraryDrawing.Shape> shapes) {
    }
}
