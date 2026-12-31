package com.stockflow.design.internal.domain;

import com.stockflow.common.json.CanonicalJson;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The images a design's layout places: an upload the customer never put on a print area is not one of them. */
public final class PlacedImages {

    private PlacedImages() {
    }

    /** The {@code assetId} of every image element of {@code layout}, on any surface; empty for a layout with none. */
    public static Set<String> idsIn(String layout) {
        Set<String> named = new HashSet<>();
        if (CanonicalJson.parse(layout) instanceof Map<?, ?> root && root.get("surfaces") instanceof Map<?, ?> surfaces) {
            for (Object surface : surfaces.values()) {
                if (surface instanceof Map<?, ?> content && content.get("elements") instanceof List<?> elements) {
                    for (Object element : elements) {
                        if (element instanceof Map<?, ?> map && "image".equals(map.get("type"))
                                && map.get("assetId") instanceof String assetId) {
                            named.add(assetId);
                        }
                    }
                }
            }
        }
        return named;
    }
}
