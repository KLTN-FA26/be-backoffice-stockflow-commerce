package com.stockflow.design.internal.domain;

import com.stockflow.common.json.CanonicalJson;
import com.stockflow.design.internal.domain.LayoutPreflight.Issue;
import com.stockflow.design.internal.domain.LayoutPreflight.Level;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintMaterialFacts;
import com.stockflow.product.api.PrintOption;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How many colours a design with images counts (kltn-docs 12 BR-05, settled 2026-12-24), on the table of cases the
 * studio's tests read too ({@code image-colour-cases.json}, copied word for word): the customer declares nothing, the
 * images are read, and what is over the method's limit blocks.
 */
class LayoutInksTest {

    private static final Set<String> COLOUR_RULES = Set.of("COLOR_COUNT_EXCEEDED", "TONE_NOT_ALLOWED",
            "WHITE_NOT_AVAILABLE", "COLOR_COUNT_UNCERTAIN");

    static Stream<Named<Map<?, ?>>> cases() throws IOException {
        try (InputStream in = LayoutInksTest.class.getResourceAsStream("/design/image-colour-cases.json")) {
            Object table = CanonicalJson.parse(new String(Objects.requireNonNull(in).readAllBytes(),
                    StandardCharsets.UTF_8));
            return ((List<?>) table).stream().map(row -> (Map<?, ?>) row)
                    .map(row -> Named.of((String) row.get("name"), row));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void coloursAreCountedFromTheImagesThemselves(Map<?, ?> row) {
        LayoutPreflight.Result result = assess(row);

        assertThat(result.countedColours()).isEqualTo(((Number) row.get("colours")).intValue());
        assertThat(result.issues().stream().map(Issue::rule).filter(COLOUR_RULES::contains).sorted().toList())
                .isEqualTo(row.get("rules"));
        boolean coordinatorDecides = "REVIEW".equals(((Map<?, ?>) row.get("method")).get("policy"));
        assertThat(result.issues()).filteredOn(issue -> Set.of("COLOR_COUNT_EXCEEDED", "TONE_NOT_ALLOWED",
                "WHITE_NOT_AVAILABLE").contains(issue.rule()))
                .allMatch(issue -> issue.level() == (coordinatorDecides ? Level.REVIEW : Level.BLOCK));
    }

    @Test
    void anImageThatCouldNotBeReadGoesToTheCoordinatorAndAnEstimateOnlyAtTheLimit() {
        Map<String, Object> unread = image(false, "UNSURE", List.of());
        Issue flag = uncertain(assess(row(3, List.of(), unread)));
        assertThat(flag.level()).isEqualTo(Level.REVIEW);
        assertThat(flag.values()).containsEntry("cause", "NOT_MEASURABLE").containsEntry("reason", "UNREADABLE")
                .containsEntry("estimated", 0).containsEntry("limit", 3);

        Map<String, Object> estimate = image(true, "UNSURE", List.of("#D82C35", "#1B2A6B"));
        assertThat(uncertain(assess(row(3, List.of(), estimate))).level()).isEqualTo(Level.NOTE);
        Issue atLimit = uncertain(assess(row(2, List.of(), estimate)));
        assertThat(atLimit.level()).isEqualTo(Level.REVIEW);
        assertThat(atLimit.values()).containsEntry("cause", "MEASURED_TONE_UNSURE").containsEntry("measuredInks", 2)
                .containsEntry("measuredColours", List.of("#D82C35", "#1B2A6B"));
    }

    /** A red ink marked white in the browser would print for nothing on white paper. */
    @Test
    void aWhiteMarkDoesNotHideAColourMeasuredInAnImage() {
        Map<String, Object> marked = new LinkedHashMap<>(Map.of("hex", "#D82C35", "white", true));
        Map<String, Object> red = image(true, "FLAT", List.of("#D82C35"));

        assertThat(assess(row(3, List.of(marked), red)).countedColours()).isEqualTo(1);

        red.put("declaredInks", List.of("#D82C35"));
        assertThat(assess(row(3, List.of(marked), red)).countedColours()).isEqualTo(1);
    }

    /** What the customer said of an ink the image really has - a spot colour - is kept. */
    @Test
    void anInkOfAnImageKeepsItsSpotMark() {
        Map<String, Object> spot = new LinkedHashMap<>(Map.of("hex", "#D82C35", "spot", true));
        Map<String, Object> flat = image(true, "FLAT", List.of("#D62A33"));
        flat.put("declaredInks", List.of("#D82C35"));
        Map<String, Object> row = row(6, List.of(spot), flat, image(true, "CONTINUOUS", List.of("#808080")));
        row.put("method", Map.of("inkMode", "PROCESS_SPOT", "maxColours", 6, "whiteInk", true, "whiteCounts", true,
                "toneMode", "PHOTO", "policy", "BLOCK"));

        // Four process colours for the photo, and the spot ink beside them.
        assertThat(assess(row).countedColours()).isEqualTo(5);
    }

    // ---- fixtures ----

    private static Issue uncertain(LayoutPreflight.Result result) {
        return result.issues().stream().filter(issue -> issue.rule().equals("COLOR_COUNT_UNCERTAIN")).findFirst()
                .orElseThrow();
    }

    private static Map<String, Object> image(boolean read, String tone, List<String> colours) {
        return new HashMap<>(Map.of("read", read, "tone", tone, "colours", colours, "nearWhite", false,
                "declaredTone", "unsure", "declaredInks", List.of()));
    }

    /** One row as the table has them: screen printing on white paper, {@code limit} colours. */
    @SafeVarargs
    private static Map<String, Object> row(int limit, List<Object> listed, Map<String, Object>... images) {
        return new HashMap<>(Map.of("material", "paper-white", "listed", listed, "texts", List.of(),
                "images", List.of(images), "method", Map.of("inkMode", "SPOT", "maxColours", limit, "whiteInk", true,
                        "whiteCounts", true, "toneMode", "SOLID", "policy", "BLOCK")));
    }

    private static LayoutPreflight.Result assess(Map<?, ?> row) {
        CupModel cup = new CupModel(80, 80, 100, 3, 5, 5, (String) row.get("material"));
        PrintArea body = new PrintArea("BODY", "Body", 0, 0, 251, 90, new PrintAreaShape.Rect(), "body");
        PrintConfig template = new PrintConfig(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SKU", "T",
                "Template", 300, List.of("image/png"), 20, null, true, cup, List.of(body), null, null, 0)
                .withMaterial(new PrintMaterialFacts(cup.material(), cup.material(),
                        "paper-white".equals(cup.material()) ? "WHITE" : "OTHER", null));
        PrintSurface wall = PrintSurface.of(cup, body);
        Map<String, Object> placement = Map.of("u", (wall.uFrom() + wall.uTo()) / 2, "v",
                (wall.vFrom() + wall.vTo()) / 2, "rotationDeg", 0, "scale", 1);

        List<Object> elements = new ArrayList<>();
        Map<String, ImageAnalysis> readings = new HashMap<>();
        Map<String, LayoutPreflight.Asset> assets = new HashMap<>();
        Set<String> used = new LinkedHashSet<>();
        for (Object item : (List<?>) row.get("images")) {
            Map<?, ?> image = (Map<?, ?>) item;
            String asset = UUID.randomUUID().toString();
            assets.put(asset, new LayoutPreflight.Asset("image/png", 2048, 1200, 1200));
            readings.put(asset, reading(image));
            elements.add(Map.of("id", asset, "type", "image", "assetId", asset, "inks", image.get("declaredInks"),
                    "tone", image.get("declaredTone"), "widthMm", 30, "heightMm", 30, "placement", placement));
        }
        for (Object colour : (List<?>) row.get("texts")) {
            used.add((String) colour);
            elements.add(Map.of("id", "text" + elements.size(), "type", "text", "content", "A", "fontCode", "roboto",
                    "color", colour, "sizePt", 14, "placement", placement));
        }
        // The list as the studio saves it: what the customer listed, and every colour in use.
        List<Object> inks = new ArrayList<>();
        for (Object listed : (List<?>) row.get("listed")) {
            inks.add(listed instanceof String hex ? Map.of("hex", hex) : listed);
            used.remove(listed);
        }
        used.forEach(hex -> inks.add(Map.of("hex", hex)));
        Map<String, Object> document = Map.of("schemaVersion", 2, "templateCode", "T", "sku", "SKU",
                "print", Map.of("methodCode", "M", "layout", "ONE_SIDE", "underbase", false, "inks", inks),
                "surfaces", Map.of("BODY", Map.of("background", Map.of("kind", "none"), "elements", elements)));
        return LayoutPreflight.assess(document, template, assets, method((Map<?, ?>) row.get("method")),
                new LayoutPreflight.ImageReadings(readings, 0));
    }

    private static ImageAnalysis reading(Map<?, ?> image) {
        if (!Boolean.TRUE.equals(image.get("read"))) {
            return ImageAnalysis.unsure(ImageAnalysis.Format.PNG, ImageAnalysis.UnsureReason.UNREADABLE);
        }
        List<String> colours = ((List<?>) image.get("colours")).stream().map(String.class::cast).toList();
        return new ImageAnalysis(ImageAnalysis.Format.PNG, ImageAnalysis.Outcome.ANALYSED,
                ImageAnalysis.UnsureReason.NONE, 1200, 1200, colours.size(), colours,
                ImageTone.valueOf((String) image.get("tone")), false, Boolean.TRUE.equals(image.get("nearWhite")),
                false);
    }

    private static PrintOption method(Map<?, ?> method) {
        BigDecimal mm = new BigDecimal("3");
        return new PrintOption(UUID.randomUUID(), UUID.randomUUID(), "M", "Method", null, "ONE_SIDE",
                (String) method.get("inkMode"), ((Number) method.get("maxColours")).intValue(),
                (Boolean) method.get("whiteInk"), (Boolean) method.get("whiteCounts"), true,
                (String) method.get("toneMode"), new BigDecimal("0.35"), new BigDecimal("8"), new BigDecimal("0.50"),
                new BigDecimal("10"), true, (String) method.get("policy"), "FLAT_DEVELOPED", new BigDecimal("60"),
                null, null, null, mm, mm, mm, mm, UUID.randomUUID(), "TYPE", "Type", Map.of(), "f".repeat(64));
    }
}
