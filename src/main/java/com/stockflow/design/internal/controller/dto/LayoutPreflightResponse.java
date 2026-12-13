package com.stockflow.design.internal.controller.dto;

import java.util.List;
import java.util.Map;

/**
 * The studio's dry run of a design's layout (design-3d-print plan §4.3): what a submission's preflight would find now,
 * with nothing changed. {@code passed} is false when a finding has level {@code BLOCK}; {@code reviewFlags} counts the
 * {@code REVIEW} findings a submission would carry to the coordinator (0 = "Tự đạt"). {@code countedColours},
 * {@code colourLimit} and {@code plates} are null for a design with no print method offered (version 1 layout, or a
 * method withdrawn). Each issue is {@code {rule, level, surfaceCode?, elementId?, message, values?}}. The print files
 * are not checked here: they are rendered when the customer submits.
 */
public record LayoutPreflightResponse(boolean passed, Integer countedColours, Integer colourLimit, Integer plates,
                                      int reviewFlags, List<Map<String, Object>> issues) {
}
