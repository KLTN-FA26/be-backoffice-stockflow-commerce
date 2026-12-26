package com.stockflow.design.internal.domain;

import com.stockflow.common.json.CanonicalJson;
import com.stockflow.design.internal.domain.LayoutPreflight.Issue;
import com.stockflow.design.internal.domain.LayoutPreflight.Level;
import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.BoxModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintAreaShape;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintMaterialFacts;
import com.stockflow.product.api.PrintOption;
import com.stockflow.product.api.ProductModel;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The preflight under a print method (design-3d-print plan §4.3, §10.1 V5-V19): each rule of the method at its level -
 * the colour count and the inks, tone and transparency, the minimum line and text, the frames, the seam, the safe lines
 * and the bleed, the server's reading of the images - on layouts of schema version 2.
 */
class LayoutPreflightPrintRulesTest {

    private static final String LOGO = "0190f3a1-0000-7000-8000-000000000001";
    private static final String PHOTO = "0190f3a1-0000-7000-8000-000000000002";
    private static final Map<String, LayoutPreflight.Asset> ASSETS = Map.of(
            LOGO, new LayoutPreflight.Asset("image/png", 2048, 1200, 1200),
            PHOTO, new LayoutPreflight.Asset("image/png", 2048, 1200, 1200));

    /** A straight cup: the wall unrolls to a rectangle 251 mm round and 90 mm tall, its band starting 5 mm down. */
    private static final CupModel PET = new CupModel(80, 80, 100, 3, 5, 5, "pet-clear");
    private static final CupModel PAPER = new CupModel(80, 80, 100, 3, 5, 5, "paper-white");

    // ---- fixtures ----

    /** A print rule, screen printing by default: three spot inks, white counted, solid tone, 60 mm frame. */
    private static final class Rule {
        String layout = "ONE_SIDE";
        String inkMode = "SPOT";
        int maxColours = 3;
        boolean whiteInk = true;
        boolean whiteCounts = true;
        boolean whiteUnderbase = true;
        String toneMode = "SOLID";
        String minLineMm = "0.35";
        String minTextPt = "8";
        String minReverseLineMm = "0.50";
        String minReverseTextPt = "10";
        boolean specialInks = true;
        String policy = "BLOCK";
        String frameWidthMm = "60";
        String seamMode;
        String seamGapMm;
        String safeMm = "3";
        String bleedMm = "3";

        PrintOption build() {
            return new PrintOption(UUID.randomUUID(), UUID.randomUUID(), "SCREEN", "Screen", null, layout, inkMode,
                    maxColours, whiteInk, whiteCounts, whiteUnderbase, toneMode, mm(minLineMm), mm(minTextPt),
                    mm(minReverseLineMm), mm(minReverseTextPt), specialInks, policy, "FLAT_DEVELOPED",
                    mm(frameWidthMm), null, seamMode, mm(seamGapMm), mm(safeMm), mm(safeMm), mm(safeMm), mm(bleedMm),
                    UUID.randomUUID(), "TYPE", "Type", Map.of(), "f".repeat(64));
        }

        private static BigDecimal mm(String value) {
            return value == null ? null : new BigDecimal(value);
        }
    }

    private static PrintConfig template(ProductModel model, List<PrintArea> areas) {
        return new PrintConfig(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "SKU", "T", "Template", 300,
                List.of("image/png", "image/jpeg"), 20, null, true, model, areas, null, null, 0);
    }

    private static PrintConfig cup(CupModel model) {
        return template(model, List.of(new PrintArea("BODY", "Body", 0, 0, 251, 90, new PrintAreaShape.Rect(),
                "body")));
    }

    private static PrintConfig bag() {
        BagModel model = new BagModel(200, 80, 300, 40, 0, "kraft-brown");
        return template(model, List.of(
                new PrintArea("FRONT", "Front", 0, 0, 200, 300, new PrintAreaShape.Rect(), "front"),
                new PrintArea("BACK", "Back", 0, 0, 200, 300, new PrintAreaShape.Rect(), "back")));
    }

    /** A box 200 x 150 x 80 mm: its lid and base 200 x 150, its walls 80 mm tall. */
    private static PrintConfig box() {
        BoxModel model = new BoxModel(200, 150, 80, "kraft-white");
        return template(model, List.of(face("TOP", 200, 150), face("FRONT", 200, 80), face("BACK", 200, 80),
                face("LEFT", 150, 80), face("RIGHT", 150, 80), face("BOTTOM", 200, 150)));
    }

    private static PrintArea face(String code, double widthMm, double heightMm) {
        return new PrintArea(code, code, 0, 0, widthMm, heightMm, new PrintAreaShape.Rect(),
                code.toLowerCase(java.util.Locale.ROOT));
    }

    private static PrintSurface wall(CupModel model) {
        return PrintSurface.of(model, cup(model).printAreas().get(0));
    }

    private static double mid(CupModel model) {
        return (wall(model).uFrom() + wall(model).uTo()) / 2;
    }

    private static double middleV(CupModel model) {
        return (wall(model).vFrom() + wall(model).vTo()) / 2;
    }

    /** A print block of {@code inks} (each a JSON object), no underbase unless said. */
    private static String print(String layout, boolean underbase, String... inks) {
        return "\"print\":{\"methodCode\":\"SCREEN\",\"layout\":\"" + layout + "\",\"underbase\":" + underbase
                + ",\"inks\":[" + String.join(",", inks) + "]}";
    }

    private static String ink(String hex) {
        return "{\"hex\":\"" + hex + "\"}";
    }

    private static String ink(String hex, String flag) {
        return "{\"hex\":\"" + hex + "\",\"" + flag + "\":true}";
    }

    private static Object doc(String print, String code, String background, String... elements) {
        return CanonicalJson.parse("{\"schemaVersion\":2,\"templateCode\":\"T\",\"sku\":\"SKU\"," + print
                + ",\"surfaces\":{\"" + code + "\":{\"background\":" + background + ",\"elements\":["
                + String.join(",", elements) + "]}}}");
    }

    private static final String NONE = "{\"kind\":\"none\"}";

    private static String image(String id, String asset, double u, double v, double size, String tone, String inks) {
        return "{\"id\":\"" + id + "\",\"type\":\"image\",\"assetId\":\"" + asset + "\",\"inks\":[" + inks + "],"
                + "\"tone\":\"" + tone + "\",\"widthMm\":" + size + ",\"heightMm\":" + size + ",\"placement\":{\"u\":"
                + u + ",\"v\":" + v + ",\"rotationDeg\":0,\"scale\":1}}";
    }

    private static String logo(double u, double v, double size) {
        return image("logo", LOGO, u, v, size, "flat", "\"#1A1A1A\"");
    }

    private static String text(String id, double u, double v, String color, double sizePt) {
        return "{\"id\":\"" + id + "\",\"type\":\"text\",\"content\":\"A\",\"fontCode\":\"roboto\",\"color\":\""
                + color + "\",\"sizePt\":" + sizePt + ",\"placement\":{\"u\":" + u + ",\"v\":" + v
                + ",\"rotationDeg\":0,\"scale\":1}}";
    }

    private static LayoutPreflight.Result assess(Object document, PrintConfig template, PrintOption rule) {
        return LayoutPreflight.assess(document, template, ASSETS, rule, LayoutPreflight.ImageReadings.NONE);
    }

    private static LayoutPreflight.Result assess(Object document, PrintConfig template, PrintOption rule,
                                                 LayoutPreflight.ImageReadings readings) {
        return LayoutPreflight.assess(document, template, ASSETS, rule, readings);
    }

    private static List<String> rules(LayoutPreflight.Result result) {
        return result.issues().stream().map(Issue::rule).toList();
    }

    private static Issue only(LayoutPreflight.Result result, String rule) {
        List<Issue> found = result.issues().stream().filter(issue -> issue.rule().equals(rule)).toList();
        assertThat(found).as(rule + " in " + rules(result)).hasSize(1);
        return found.get(0);
    }

    /** One black logo in the frame of a PET cup: nothing to say. */
    private Object cleanCup(String print) {
        return doc(print, "BODY", NONE, logo(mid(PET), middleV(PET), 30));
    }

    // ---- the colour count ----

    @Test
    void theInksAreCountedAndOverTheLimitBlocksOrGoesToReviewByThePolicy() {
        Rule rule = new Rule();
        String three = print("ONE_SIDE", false, ink("#1A1A1A"), ink("#FF0000"), ink("#00FF00"));
        String four = print("ONE_SIDE", false, ink("#1A1A1A"), ink("#FF0000"), ink("#00FF00"), ink("#0000FF"));

        LayoutPreflight.Result within = assess(cleanCup(three), cup(PET), rule.build());
        assertThat(within.issues()).isEmpty();
        assertThat(within.countedColours()).isEqualTo(3);
        assertThat(within.colourLimit()).isEqualTo(3);
        assertThat(within.plates()).isEqualTo(3);

        LayoutPreflight.Result over = assess(cleanCup(four), cup(PET), rule.build());
        Issue exceeded = only(over, "COLOR_COUNT_EXCEEDED");
        assertThat(exceeded.level()).isEqualTo(Level.BLOCK);
        assertThat(exceeded.surfaceCode()).isNull();
        assertThat(exceeded.values()).containsEntry("counted", 4).containsEntry("limit", 3);
        assertThat(over.blocked()).isTrue();

        rule.policy = "REVIEW";
        LayoutPreflight.Result reviewed = assess(cleanCup(four), cup(PET), rule.build());
        assertThat(only(reviewed, "COLOR_COUNT_EXCEEDED").level()).isEqualTo(Level.REVIEW);
        assertThat(reviewed.blocked()).isFalse();
        assertThat(reviewed.reviewFlags()).extracting(Issue::rule).containsExactly("COLOR_COUNT_EXCEEDED");
    }

    @Test
    void moreThanTwelveColoursIsRefusedEvenUnderAReviewPolicy() {
        Rule rule = new Rule();
        rule.policy = "REVIEW";
        String[] inks = new String[13];
        for (int i = 0; i < inks.length; i++) {
            inks[i] = ink(String.format("#%02X1010", 0x20 + i * 8));
        }
        LayoutPreflight.Result thirteen = assess(cleanCup(print("ONE_SIDE", false, inks)), cup(PET), rule.build());
        assertThat(thirteen.countedColours()).isEqualTo(13);
        assertThat(only(thirteen, "COLOR_COUNT_EXCEEDED").level()).isEqualTo(Level.BLOCK);
        assertThat(thirteen.blocked()).isTrue();

        LayoutPreflight.Result twelve = assess(cleanCup(print("ONE_SIDE", false,
                java.util.Arrays.copyOf(inks, 12))), cup(PET), rule.build());
        assertThat(only(twelve, "COLOR_COUNT_EXCEEDED").level()).isEqualTo(Level.REVIEW);
        assertThat(twelve.blocked()).isFalse();
    }

    @Test
    void whiteIsAnInkOnAClearCupCountedOnlyWhenTheMethodCountsWhiteAndNoInkOnWhitePaper() {
        Rule rule = new Rule();
        String withWhite = print("ONE_SIDE", false, ink("#1A1A1A"), ink("#FFFFFF", "white"));

        LayoutPreflight.Result counted = assess(cleanCup(withWhite), cup(PET), rule.build());
        assertThat(counted.countedColours()).isEqualTo(2);
        assertThat(counted.plates()).isEqualTo(2);

        rule.whiteCounts = false;
        LayoutPreflight.Result notCounted = assess(cleanCup(withWhite), cup(PET), rule.build());
        assertThat(notCounted.countedColours()).isEqualTo(1);
        assertThat(notCounted.plates()).isEqualTo(2);

        rule.whiteInk = false;
        Issue refused = only(assess(cleanCup(withWhite), cup(PET), rule.build()), "WHITE_NOT_AVAILABLE");
        assertThat(refused.level()).isEqualTo(Level.BLOCK);
        assertThat(refused.values()).containsEntry("hex", "#FFFFFF");
        // An ink that reads as white is white, whatever its flag says.
        assertThat(rules(assess(cleanCup(print("ONE_SIDE", false, ink("#1A1A1A"), ink("#FEFEFE"))), cup(PET),
                rule.build()))).containsExactly("WHITE_NOT_AVAILABLE");

        // On a white stock white is the stock: not counted, not refused. The base is the print material's tone
        // (product owner, 2026-12-20: materials are data), never its code - a material added later counts the same.
        Object onPaper = doc(withWhite, "BODY", NONE, logo(mid(PAPER), middleV(PAPER), 30));
        for (PrintMaterialFacts white : List.of(new PrintMaterialFacts("paper-white", "Giấy trắng", "WHITE", null),
                new PrintMaterialFacts("paper-cream", "Giấy kem", "WHITE", null))) {
            LayoutPreflight.Result paper = assess(onPaper, cup(PAPER).withMaterial(white), rule.build());
            assertThat(paper.issues()).isEmpty();
            assertThat(paper.countedColours()).isEqualTo(1);
            assertThat(paper.plates()).isEqualTo(1);
        }
        // The same paper with a base that is not white: white is an ink again.
        assertThat(rules(assess(onPaper, cup(PAPER).withMaterial(
                new PrintMaterialFacts("paper-white", "Giấy trắng", "OTHER", null)), rule.build())))
                .containsExactly("WHITE_NOT_AVAILABLE");
    }

    @Test
    void anUnderbaseIsOneMorePlateAndNeedsAMethodThatLaysOne() {
        Rule rule = new Rule();
        String under = print("ONE_SIDE", true, ink("#1A1A1A"));

        LayoutPreflight.Result laid = assess(cleanCup(under), cup(PET), rule.build());
        assertThat(laid.issues()).isEmpty();
        assertThat(laid.countedColours()).isEqualTo(2);
        assertThat(laid.plates()).isEqualTo(2);

        rule.whiteUnderbase = false;
        assertThat(only(assess(cleanCup(under), cup(PET), rule.build()), "UNDERBASE_NOT_AVAILABLE").level())
                .isEqualTo(Level.BLOCK);
    }

    @Test
    void aProcessMethodPrintsAPhotoOrManyInksAsFourColoursPlusItsSpotInks() {
        Rule rule = new Rule();
        rule.inkMode = "PROCESS_SPOT";
        rule.maxColours = 6;
        rule.toneMode = "PHOTO";
        String spotAndBlack = print("ONE_SIDE", false, ink("#1A1A1A"), ink("#D40000", "spot"));
        Object photo = doc(spotAndBlack, "BODY", NONE,
                image("photo", PHOTO, mid(PET), middleV(PET), 30, "continuous", "\"#1A1A1A\""));

        assertThat(assess(photo, cup(PET), rule.build()).countedColours()).isEqualTo(5);
        // Two solid inks, no photo: two plates.
        assertThat(assess(cleanCup(spotAndBlack), cup(PET), rule.build()).countedColours()).isEqualTo(2);
        // Five solid inks print as the four process colours.
        String five = print("ONE_SIDE", false, ink("#1A1A1A"), ink("#FF0000"), ink("#00FF00"), ink("#0000FF"),
                ink("#FFFF00"));
        assertThat(assess(cleanCup(five), cup(PET), rule.build()).countedColours()).isEqualTo(4);

        rule.inkMode = "PROCESS";
        Issue spot = only(assess(cleanCup(spotAndBlack), cup(PET), rule.build()), "INK_NOT_ALLOWED");
        assertThat(spot.level()).isEqualTo(Level.BLOCK);
        assertThat(spot.values()).containsEntry("hex", "#D40000").containsEntry("reason", "SPOT");
    }

    @Test
    void aSpecialInkIsCheckedByAPersonWhereTakenAndRefusedElsewhere() {
        Rule rule = new Rule();
        String gold = print("ONE_SIDE", false, ink("#1A1A1A"), ink("#D4AF37", "special"));

        Issue checked = only(assess(cleanCup(gold), cup(PET), rule.build()), "SPECIAL_INK");
        assertThat(checked.level()).isEqualTo(Level.REVIEW);

        rule.specialInks = false;
        Issue refused = only(assess(cleanCup(gold), cup(PET), rule.build()), "INK_NOT_ALLOWED");
        assertThat(refused.level()).isEqualTo(Level.BLOCK);
        assertThat(refused.values()).containsEntry("reason", "SPECIAL");
    }

    @Test
    void aOneColourRuleTakesOneInkOfAnyHueAndFollowsTheMethodsPolicyOverIt() {
        // Task 5.1: what "black only" became - a rule of one colour (a variant exception) - with no hue forced.
        Rule rule = new Rule();
        rule.maxColours = 1;
        rule.policy = "REVIEW";
        Object red = doc(print("ONE_SIDE", false, ink("#FF0000")), "BODY", NONE,
                image("logo", LOGO, mid(PET), middleV(PET), 30, "flat", "\"#FF0000\""));

        LayoutPreflight.Result one = assess(red, cup(PET), rule.build());

        assertThat(one.colourLimit()).isEqualTo(1);
        assertThat(rules(one)).doesNotContain("COLOR_NOT_ALLOWED", "COLOR_COUNT_EXCEEDED");
        Object two = doc(print("ONE_SIDE", false, ink("#000000"), ink("#FF0000")), "BODY", NONE,
                image("logo", LOGO, mid(PET), middleV(PET), 30, "flat", "\"#000000\""));
        assertThat(only(assess(two, cup(PET), rule.build()), "COLOR_COUNT_EXCEEDED").level())
                .isEqualTo(Level.REVIEW);
    }

    @Test
    void aVersionOneLayoutCountsNothingAndAsksNoRuleOfTheMethod() {
        Object v1 = CanonicalJson.parse("{\"schemaVersion\":1,\"templateCode\":\"T\",\"sku\":\"SKU\",\"surfaces\":"
                + "{\"BODY\":{\"background\":{\"kind\":\"none\"},\"elements\":[" + logo(20, middleV(PET), 30) + "]}}}");

        LayoutPreflight.Result result = assess(v1, cup(PET), new Rule().build());

        // Only the template's area applies: 20 mm round the wall is on it, though outside the method's frame.
        assertThat(result.issues()).isEmpty();
        assertThat(result.countedColours()).isNull();
        assertThat(result.plates()).isNull();
    }

    // ---- tone, transparency, lines and text ----

    @Test
    void aPhotoUnderSolidInksBlocksOrGoesToReviewAndIsFineUnderAPhotoMethod() {
        Rule rule = new Rule();
        Object photo = doc(print("ONE_SIDE", false, ink("#1A1A1A")), "BODY", NONE,
                image("photo", PHOTO, mid(PET), middleV(PET), 30, "continuous", "\"#1A1A1A\""));

        Issue tone = only(assess(photo, cup(PET), rule.build()), "TONE_NOT_ALLOWED");
        assertThat(tone.level()).isEqualTo(Level.BLOCK);
        assertThat(tone.elementId()).isEqualTo("photo");
        assertThat(tone.values()).containsEntry("tone", "continuous").containsEntry("toneMode", "SOLID");

        rule.policy = "REVIEW";
        assertThat(only(assess(photo, cup(PET), rule.build()), "TONE_NOT_ALLOWED").level()).isEqualTo(Level.REVIEW);

        rule.toneMode = "PHOTO";
        rule.inkMode = "PROCESS_SPOT";
        rule.maxColours = 6;
        assertThat(rules(assess(photo, cup(PET), rule.build()))).doesNotContain("TONE_NOT_ALLOWED");
    }

    @Test
    void transparencyIsRefusedUnderSolidInksOnly() {
        Rule rule = new Rule();
        String faded = logo(mid(PET), middleV(PET), 30).replace("\"type\"", "\"opacity\":0.5,\"type\"");
        Object document = doc(print("ONE_SIDE", false, ink("#1A1A1A")), "BODY", NONE, faded);

        Issue issue = only(assess(document, cup(PET), rule.build()), "TRANSPARENCY_NOT_ALLOWED");
        assertThat(issue.level()).isEqualTo(Level.BLOCK);
        assertThat(issue.values()).containsEntry("opacity", 0.5);
        // The studio library's elements too (kltn-docs 12 §4.13).
        Object shape = doc(print("ONE_SIDE", false, ink("#1A1A1A")), "BODY", NONE, "{\"id\":\"leaf\",\"type\":\"shape\","
                + "\"opacity\":0.5,\"widthMm\":20,\"heightMm\":20,\"placement\":{\"u\":" + mid(PET) + ",\"v\":"
                + middleV(PET) + ",\"rotationDeg\":0,\"scale\":1}}");
        assertThat(rules(assess(shape, cup(PET), rule.build()))).containsExactly("TRANSPARENCY_NOT_ALLOWED");

        rule.toneMode = "TINT";
        assertThat(rules(assess(document, cup(PET), rule.build()))).doesNotContain("TRANSPARENCY_NOT_ALLOWED");
    }

    @Test
    void smallTextAndThinLinesAreNotesAndReverseOnesAreHeldToTheReverseMinimums() {
        Rule rule = new Rule();
        String inks = print("ONE_SIDE", false, ink("#1A1A1A"), ink("#FFFFFF", "white"));
        double u = mid(PET);
        double v = middleV(PET);

        Issue small = only(assess(doc(inks, "BODY", NONE, text("t", u, v, "#1A1A1A", 6)), cup(PET), rule.build()),
                "TEXT_TOO_SMALL");
        assertThat(small.level()).isEqualTo(Level.NOTE);
        assertThat(small.values()).containsEntry("sizePt", 6.0).containsEntry("minPt", 8.0)
                .containsEntry("reverse", false);
        assertThat(rules(assess(doc(inks, "BODY", NONE, text("t", u, v, "#1A1A1A", 9)), cup(PET), rule.build())))
                .isEmpty();
        // White on a background is reverse: 9 pt is under the 10 pt reverse minimum.
        String background = "{\"kind\":\"color\",\"color\":\"#1A1A1A\"}";
        Issue reverse = only(assess(doc(inks, "BODY", background, text("t", u, v, "#FFFFFF", 9)), cup(PET),
                rule.build()), "TEXT_TOO_SMALL");
        assertThat(reverse.values()).containsEntry("reverse", true).containsEntry("minPt", 10.0);

        String stroke = "{\"id\":\"pen\",\"type\":\"drawing\",\"strokes\":[{\"mode\":\"draw\",\"color\":\"#1A1A1A\","
                + "\"sizeMm\":0.2,\"points\":[[0,0],[5,5]]}],\"placement\":{\"u\":" + u + ",\"v\":" + v
                + ",\"rotationDeg\":0,\"scale\":1}}";
        Issue thin = only(assess(doc(inks, "BODY", NONE, stroke), cup(PET), rule.build()), "TOO_THIN");
        assertThat(thin.level()).isEqualTo(Level.NOTE);
        assertThat(thin.values()).containsEntry("sizeMm", 0.2).containsEntry("minMm", 0.35);
    }

    // ---- frames, seam, safe lines, bleed ----

    @Test
    void onOneSideAnElementStaysInTheFrameWithinTheBleedAndShouldKeepInsideTheSafeLines() {
        PrintOption rule = new Rule().build();
        String inks = print("ONE_SIDE", false, ink("#1A1A1A"));
        double mid = mid(PET);
        double v = middleV(PET);

        assertThat(assess(doc(inks, "BODY", NONE, logo(mid, v, 30)), cup(PET), rule).issues()).isEmpty();
        // On the wall but a quarter round from the front: outside the 60 mm frame.
        Issue outside = only(assess(doc(inks, "BODY", NONE, logo(mid - 60, v, 30)), cup(PET), rule),
                "OUTSIDE_PRINT_AREA");
        assertThat(outside.level()).isEqualTo(Level.BLOCK);
        assertThat(outside.values()).containsEntry("framed", true).containsEntry("bleedMm", 3.0);
        // 1 mm past the frame's edge is in the 3 mm bleed, but past the 3 mm safe line.
        Issue safe = only(assess(doc(inks, "BODY", NONE, logo(mid + 16, v, 30)), cup(PET), rule),
                "CROSSES_SAFE_AREA");
        assertThat(safe.level()).isEqualTo(Level.NOTE);
        assertThat(safe.values()).containsEntry("sides", List.of("SIDE"));
        // 5 mm past is past the bleed.
        assertThat(rules(assess(doc(inks, "BODY", NONE, logo(mid + 20, v, 30)), cup(PET), rule)))
                .containsExactly("OUTSIDE_PRINT_AREA");
        // Near the top of the band.
        double top = wall(PET).vFrom() + 16;
        assertThat(only(assess(doc(inks, "BODY", NONE, logo(mid, top, 30)), cup(PET), rule), "CROSSES_SAFE_AREA")
                .values()).containsEntry("sides", List.of("TOP"));
    }

    @Test
    void onTwoSidesTheFramesAreHalfwayRoundFromEachOther() {
        Rule rule = new Rule();
        rule.layout = "TWO_SIDES";
        String inks = print("TWO_SIDES", false, ink("#1A1A1A"));
        PrintSurface wall = wall(PET);
        double around = wall.uTo() - wall.uFrom();
        double v = middleV(PET);

        assertThat(assess(doc(inks, "BODY", NONE, logo(wall.uFrom() + around / 4, v, 30)), cup(PET), rule.build())
                .issues()).isEmpty();
        assertThat(assess(doc(inks, "BODY", NONE, logo(wall.uFrom() + 3 * around / 4, v, 30)), cup(PET),
                rule.build()).issues()).isEmpty();
        assertThat(rules(assess(doc(inks, "BODY", NONE, logo(mid(PET), v, 30)), cup(PET), rule.build())))
                .containsExactly("OUTSIDE_PRINT_AREA");
    }

    @Test
    void allRoundTheSeamIsKeptClearByItsModeAndABackgroundIsExempt() {
        Rule rule = new Rule();
        rule.layout = "FULL_WRAP";
        rule.frameWidthMm = null;
        rule.seamMode = "GAP";
        rule.seamGapMm = "10";
        String inks = print("FULL_WRAP", false, ink("#1A1A1A"));
        PrintSurface wall = wall(PET);
        double v = middleV(PET);
        Object onSeam = doc(inks, "BODY", NONE, logo(wall.uFrom() + 6, v, 10));

        Issue gap = only(assess(onSeam, cup(PET), rule.build()), "ON_SEAM");
        assertThat(gap.level()).isEqualTo(Level.BLOCK);
        assertThat(gap.values()).containsEntry("seamMode", "GAP").containsEntry("seamGapMm", 10.0);
        // Anywhere else round the cup.
        assertThat(assess(doc(inks, "BODY", NONE, logo(mid(PET), v, 30)), cup(PET), rule.build()).issues()).isEmpty();

        rule.seamMode = "GLUE";
        assertThat(only(assess(onSeam, cup(PET), rule.build()), "ON_SEAM").level()).isEqualTo(Level.BLOCK);
        rule.seamMode = "OVERLAP";
        assertThat(only(assess(onSeam, cup(PET), rule.build()), "ON_SEAM").level()).isEqualTo(Level.NOTE);

        // A background colour, and an image covering the whole wall, run through the seam on purpose.
        rule.seamMode = "GAP";
        String background = "{\"kind\":\"color\",\"color\":\"#1A1A1A\"}";
        assertThat(assess(doc(inks, "BODY", background), cup(PET), rule.build()).issues()).isEmpty();
        String cover = image("cover", PHOTO, mid(PET), v, 400, "flat", "\"#1A1A1A\"");
        assertThat(rules(assess(doc(inks, "BODY", NONE, cover), cup(PET), rule.build())))
                .doesNotContain("ON_SEAM", "OUTSIDE_PRINT_AREA", "CROSSES_SAFE_AREA");
    }

    @Test
    void aBagFaceTheLayoutDoesNotPrintMustStayEmpty() {
        Rule rule = new Rule();
        rule.frameWidthMm = null;
        String logo = logo(100, 150, 40);

        Issue back = only(assess(doc(print("ONE_SIDE", false, ink("#1A1A1A")), "BACK", NONE, logo), bag(),
                rule.build()), "SURFACE_NOT_IN_LAYOUT");
        assertThat(back.level()).isEqualTo(Level.BLOCK);
        assertThat(back.surfaceCode()).isEqualTo("BACK");
        assertThat(back.values()).containsEntry("printLayout", "ONE_SIDE");

        rule.layout = "TWO_SIDES";
        assertThat(assess(doc(print("TWO_SIDES", false, ink("#1A1A1A")), "BACK", NONE, logo), bag(), rule.build())
                .issues()).isEmpty();
    }

    /** Owner decision 2026-12-26: one side is the lid, two sides the lid and the front, all round the six faces. */
    @Test
    void aBoxPrintsItsLidItsLidAndFrontOrAllSixFaces() {
        Map<String, List<String>> printed = Map.of("ONE_SIDE", List.of("TOP"), "TWO_SIDES", List.of("TOP", "FRONT"),
                "FULL_WRAP", List.of("TOP", "FRONT", "BACK", "LEFT", "RIGHT", "BOTTOM"));
        printed.forEach((layout, faces) -> {
            Rule rule = new Rule();
            rule.layout = layout;
            rule.frameWidthMm = null;
            for (PrintArea area : box().printAreas()) {
                LayoutPreflight.Result result = assess(doc(print(layout, false, ink("#1A1A1A")), area.code(), NONE,
                        logo(area.widthMm() / 2, area.heightMm() / 2, 40)), box(), rule.build());
                if (faces.contains(area.code())) {
                    assertThat(result.issues()).as(layout + " on " + area.code()).isEmpty();
                } else {
                    Issue refused = only(result, "SURFACE_NOT_IN_LAYOUT");
                    assertThat(refused.level()).isEqualTo(Level.BLOCK);
                    assertThat(refused.surfaceCode()).isEqualTo(area.code());
                    assertThat(refused.values()).containsEntry("printLayout", layout);
                }
            }
        });
    }

    @Test
    void aBoxFaceIsPrintedToItsEdgesWithItsBleedAndTakesABackground() {
        Rule rule = new Rule();
        rule.frameWidthMm = null;
        rule.safeMm = "0";
        String inks = print("ONE_SIDE", false, ink("#1A1A1A"));

        assertThat(assess(doc(inks, "TOP", "{\"kind\":\"color\",\"color\":\"#1A1A1A\"}"), box(), rule.build())
                .issues()).isEmpty();
        // 2 mm over the lid's right edge is in the 3 mm bleed; 5 mm is past it.
        assertThat(assess(doc(inks, "TOP", NONE, logo(182, 75, 40)), box(), rule.build()).issues()).isEmpty();
        assertThat(rules(assess(doc(inks, "TOP", NONE, logo(185, 75, 40)), box(), rule.build())))
                .containsExactly("OUTSIDE_PRINT_AREA");
    }

    @Test
    void aCupPrintedInFramesTakesNoBackgroundButAllRoundAndABagFaceDo() {
        Rule rule = new Rule();
        String background = "{\"kind\":\"color\",\"color\":\"#1A1A1A\"}";

        Issue oneSide = only(assess(doc(print("ONE_SIDE", false, ink("#1A1A1A")), "BODY", background), cup(PET),
                rule.build()), "BACKGROUND_IN_FRAMES");
        assertThat(oneSide.level()).isEqualTo(Level.BLOCK);
        assertThat(oneSide.surfaceCode()).isEqualTo("BODY");
        assertThat(oneSide.values()).containsEntry("printLayout", "ONE_SIDE");

        rule.layout = "TWO_SIDES";
        assertThat(rules(assess(doc(print("TWO_SIDES", false, ink("#1A1A1A")), "BODY", background), cup(PET),
                rule.build()))).contains("BACKGROUND_IN_FRAMES");

        rule.layout = "FULL_WRAP";
        rule.frameWidthMm = null;
        rule.seamMode = "GAP";
        rule.seamGapMm = "10";
        assertThat(rules(assess(doc(print("FULL_WRAP", false, ink("#1A1A1A")), "BODY", background), cup(PET),
                rule.build()))).doesNotContain("BACKGROUND_IN_FRAMES");

        Rule bag = new Rule();
        bag.frameWidthMm = null;
        assertThat(rules(assess(doc(print("ONE_SIDE", false, ink("#1A1A1A")), "FRONT", background), bag(),
                bag.build()))).doesNotContain("BACKGROUND_IN_FRAMES");
    }

    @Test
    void onATaperedCupTheFrameIsCentredOnTheFrontToo() {
        CupModel tapered = new CupModel(90, 60, 110, 3, 6, 8, "pet-clear");
        PrintConfig template = cup(tapered);
        PrintSurface wall = PrintSurface.of(tapered, template.printAreas().get(0));
        double v = (wall.vFrom() + wall.vTo()) / 2;
        double mid = (wall.uFrom() + wall.uTo()) / 2;
        String inks = print("ONE_SIDE", false, ink("#1A1A1A"));

        assertThat(assess(doc(inks, "BODY", NONE, logo(mid, v, 30)), template, new Rule().build()).issues())
                .isEmpty();
        assertThat(rules(assess(doc(inks, "BODY", NONE, logo(mid - 60, v, 30)), template, new Rule().build())))
                .containsExactly("OUTSIDE_PRINT_AREA");
    }

    // ---- the server's reading of the images ----

    private static ImageAnalysis measured(int colours, ImageTone tone) {
        return new ImageAnalysis(ImageAnalysis.Format.PNG, ImageAnalysis.Outcome.ANALYSED,
                ImageAnalysis.UnsureReason.NONE, 1200, 1200, colours,
                List.of("#1A1A1A", "#FF0000", "#00FF00", "#0000FF").subList(0, Math.min(colours, 4)), tone, false,
                false, false);
    }

    @Test
    void theSameImagePlacedTwiceIsFlaggedOnceAndImagesNotReadAreFlagged() {
        LayoutPreflight.ImageReadings estimate = new LayoutPreflight.ImageReadings(
                Map.of(LOGO, measured(2, ImageTone.UNSURE)), 0);
        String second = image("again", LOGO, mid(PET) + 10, middleV(PET), 10, "flat", "\"#1A1A1A\"");
        Object twice = doc(print("ONE_SIDE", false, ink("#1A1A1A")), "BODY", NONE,
                logo(mid(PET) - 10, middleV(PET), 10), second);

        LayoutPreflight.Result result = assess(twice, cup(PET), new Rule().build(), estimate);
        assertThat(rules(result)).containsExactly("COLOR_COUNT_UNCERTAIN");
        assertThat(only(result, "COLOR_COUNT_UNCERTAIN").elementId()).isEqualTo("logo");

        LayoutPreflight.ImageReadings skipped = new LayoutPreflight.ImageReadings(Map.of(), 3);
        Issue unread = only(assess(cleanCup(print("ONE_SIDE", false, ink("#1A1A1A"))), cup(PET), new Rule().build(),
                skipped), "IMAGES_NOT_ANALYSED");
        assertThat(unread.level()).isEqualTo(Level.REVIEW);
        assertThat(unread.values()).containsEntry("analysed", 0).containsEntry("skipped", 3);
    }

    // ---- the white of an image where the method has none (settled 2026-12-25: the coordinator sees it too) ----

    private static LayoutPreflight.ImageReadings white(ImageTone tone, String... colours) {
        return new LayoutPreflight.ImageReadings(Map.of(LOGO, new ImageAnalysis(ImageAnalysis.Format.PNG,
                ImageAnalysis.Outcome.ANALYSED, ImageAnalysis.UnsureReason.NONE, 1200, 1200, colours.length,
                List.of(colours), tone, false, true, false)), 0);
    }

    private static final String BARE = "WHITE_AREAS_BARE";

    @Test
    void theWhiteAnImageLeavesBareIsFlaggedForTheCoordinator() {
        Rule offset = new Rule();
        offset.whiteInk = false;
        Object layout = cleanCup(print("ONE_SIDE", false, ink("#1A1A1A")));

        LayoutPreflight.Result some = assess(layout, cup(PET), offset.build(),
                white(ImageTone.FLAT, "#1A1A1A", "#FFFFFF"));
        assertThat(some.blocked()).isFalse();
        assertThat(some.countedColours()).isEqualTo(1);
        assertThat(some.reviewFlags()).singleElement().satisfies(flag -> {
            assertThat(flag.rule()).isEqualTo(BARE);
            assertThat(flag.elementId()).isEqualTo("logo");
            assertThat(flag.surfaceCode()).isEqualTo("BODY");
            assertThat(flag.values()).containsExactly(Map.entry("allWhite", false));
        });

        // An all-white logo prints nothing at all: the flag says so.
        LayoutPreflight.Result all = assess(layout, cup(PET), offset.build(), white(ImageTone.FLAT, "#FFFFFF"));
        assertThat(only(all, BARE).values()).containsExactly(Map.entry("allWhite", true));
    }

    @Test
    void whiteThatPrintsOrIsThePaperIsNotFlagged() {
        LayoutPreflight.ImageReadings logo = white(ImageTone.FLAT, "#1A1A1A", "#FFFFFF");
        Object layout = cleanCup(print("ONE_SIDE", false, ink("#1A1A1A")));
        Rule rule = new Rule();
        assertThat(rules(assess(layout, cup(PET), rule.build(), logo))).doesNotContain(BARE);

        rule.whiteInk = false;
        PrintConfig paper = cup(PAPER).withMaterial(new PrintMaterialFacts("paper-white", "Giấy trắng", "WHITE", null));
        assertThat(rules(assess(doc(print("ONE_SIDE", false, ink("#1A1A1A")), "BODY", NONE,
                logo(mid(PAPER), middleV(PAPER), 30)), paper, rule.build(), logo))).doesNotContain(BARE);
        // No white in it, or not read: nothing to say of its white.
        assertThat(rules(assess(layout, cup(PET), rule.build(), new LayoutPreflight.ImageReadings(
                Map.of(LOGO, measured(1, ImageTone.FLAT)), 0)))).doesNotContain(BARE);
        assertThat(rules(assess(layout, cup(PET), rule.build()))).doesNotContain(BARE);
    }

    @Test
    void theBareWhiteIsSaidOncePerImageBesideItsOtherFlagsAndNotOfAnImageRefusedAnyway() {
        Rule rule = new Rule();
        rule.whiteInk = false;
        rule.maxColours = 1;
        String second = image("again", LOGO, mid(PET) + 10, middleV(PET), 10, "flat", "\"#1A1A1A\"");
        Object twice = doc(print("ONE_SIDE", false, ink("#1A1A1A")), "BODY", NONE,
                logo(mid(PET) - 10, middleV(PET), 10), second);
        LayoutPreflight.Result unsure = assess(twice, cup(PET), rule.build(),
                white(ImageTone.UNSURE, "#1A1A1A", "#FFFFFF"));
        assertThat(rules(unsure)).containsExactly("COLOR_COUNT_UNCERTAIN", BARE);
        assertThat(only(unsure, BARE).elementId()).isEqualTo("logo");

        // A photo under solid inks is refused: its white is not worth a word, unless the coordinator decides on it.
        Object photo = cleanCup(print("ONE_SIDE", false));
        LayoutPreflight.ImageReadings sky = white(ImageTone.CONTINUOUS, "#8090A0", "#FFFFFF");
        assertThat(rules(assess(photo, cup(PET), rule.build(), sky))).contains("TONE_NOT_ALLOWED").doesNotContain(BARE);
        rule.policy = "REVIEW";
        LayoutPreflight.Result decided = assess(photo, cup(PET), rule.build(), sky);
        assertThat(rules(decided)).contains("TONE_NOT_ALLOWED", BARE);
        assertThat(only(decided, BARE).values()).containsExactly(Map.entry("allWhite", false));
    }

    @Test
    void theMapsSentToTheClientCarryTheLevel() {
        LayoutPreflight.Result result = assess(cleanCup(print("ONE_SIDE", false, ink("#1A1A1A"),
                ink("#D4AF37", "special"))), cup(PET), new Rule().build());

        assertThat(LayoutPreflight.asMaps(result.issues())).singleElement()
                .satisfies(map -> assertThat(map).containsEntry("rule", "SPECIAL_INK").containsEntry("level", "REVIEW"));
    }
}
