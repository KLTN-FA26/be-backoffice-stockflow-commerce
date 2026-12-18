package com.stockflow.design.internal.controller.dto;

import com.stockflow.design.internal.domain.ImageAnalysis;
import java.util.List;

/**
 * The server's colour reading of one design image (studio prefill of inks): what the submission's preflight will
 * measure too. An estimate for a PNG or JPEG - near colours merged, edges and specks ignored - so the studio fills it
 * in as a suggestion the customer may change, never as a rule.
 *
 * @param format          {@code PNG}, {@code JPEG}, {@code SVG} or {@code OTHER}
 * @param outcome         {@code ANALYSED}, or {@code UNSURE} when the image could not be measured
 * @param reason          why it was not measured; {@code NONE} when it was
 * @param colourCount     the flat inks counted
 * @param dominantColours those inks as {@code #RRGGBB}, largest share first
 * @param tone            {@code FLAT}, {@code CONTINUOUS} or {@code UNSURE}
 * @param nearWhite       whether it has near-white areas, a white ink on a clear or brown material
 */
public record DesignAssetAnalysisResponse(String format, String outcome, String reason, int colourCount,
                                          List<String> dominantColours, String tone, boolean nearWhite) {

    public static DesignAssetAnalysisResponse of(ImageAnalysis analysis) {
        return new DesignAssetAnalysisResponse(analysis.format().name(), analysis.outcome().name(),
                analysis.reason().name(), analysis.colourCount(), analysis.dominantColours(), analysis.tone().name(),
                analysis.nearWhite());
    }
}
