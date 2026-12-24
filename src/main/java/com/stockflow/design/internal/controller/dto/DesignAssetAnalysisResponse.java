package com.stockflow.design.internal.controller.dto;

import com.stockflow.design.internal.domain.ImageAnalysis;
import java.util.List;

/**
 * The server's colour reading of one design image: what the submission's preflight counts too, so the studio writes it
 * into the layout and shows it, and the customer declares nothing (kltn-docs 12 §4.2). For a PNG, JPEG or WebP near
 * colours are merged, edges and specks ignored.
 *
 * @param format          {@code PNG}, {@code JPEG}, {@code WEBP}, {@code SVG} or {@code OTHER}
 * @param outcome         {@code ANALYSED}, or {@code UNSURE} when the image could not be measured
 * @param reason          why it was not measured; {@code NONE} when it was
 * @param colourCount     the flat inks counted
 * @param dominantColours those inks as {@code #RRGGBB}, largest share first
 * @param tone            {@code FLAT}, {@code CONTINUOUS} or {@code UNSURE}
 * @param nearWhite       whether it has near-white areas, a white ink on a clear or brown material
 * @param whiteBackground whether it lies on a white ground of its own, which such a material prints as a white box
 */
public record DesignAssetAnalysisResponse(String format, String outcome, String reason, int colourCount,
                                          List<String> dominantColours, String tone, boolean nearWhite,
                                          boolean whiteBackground) {

    public static DesignAssetAnalysisResponse of(ImageAnalysis analysis) {
        return new DesignAssetAnalysisResponse(analysis.format().name(), analysis.outcome().name(),
                analysis.reason().name(), analysis.colourCount(), analysis.dominantColours(), analysis.tone().name(),
                analysis.nearWhite(), analysis.whiteBackground());
    }
}
