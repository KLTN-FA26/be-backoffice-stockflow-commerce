package com.stockflow.design.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.json.CanonicalJson;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a saved layout must be (kltn-docs 12 §4.2, BR-04), and the draft rules of a customer's design (BR-03, BR-16,
 * B37).
 */
class DesignDocumentRulesTest {

    private static final String ASSET = "0190f3a1-0000-7000-8000-000000000001";
    private static final DesignDocumentRules.Frame BAG = new DesignDocumentRules.Frame("BAG-4", "BAG-M",
            List.of("FRONT", "BACK", "LEFT", "RIGHT"), Set.of(ASSET));

    private static Object parsed(String json) {
        return CanonicalJson.parse(json);
    }

    private static String layout(String surfaces) {
        return "{\"schemaVersion\":1,\"templateCode\":\"BAG-4\",\"sku\":\"BAG-M\",\"surfaces\":{" + surfaces + "}}";
    }

    private static String surface(String code, String elements) {
        return "\"" + code + "\":{\"background\":{\"kind\":\"none\"},\"elements\":[" + elements + "]}";
    }

    @Test
    void aNewDesignStartsWithOneEmptySurfacePerPrintAreaAsTheStudioDoes() {
        String empty = CanonicalJson.canonical(DesignDocumentRules.empty(BAG));

        assertThat(empty).isEqualTo("{\"schemaVersion\":1,\"sku\":\"BAG-M\",\"surfaces\":{"
                + "\"BACK\":{\"background\":{\"kind\":\"none\"},\"elements\":[]},"
                + "\"FRONT\":{\"background\":{\"kind\":\"none\"},\"elements\":[]},"
                + "\"LEFT\":{\"background\":{\"kind\":\"none\"},\"elements\":[]},"
                + "\"RIGHT\":{\"background\":{\"kind\":\"none\"},\"elements\":[]}},\"templateCode\":\"BAG-4\"}");
        assertThat(DesignDocumentRules.problem(parsed(empty), BAG)).isNull();
    }

    @Test
    void aLayoutOfThisDesignWithItsOwnImagesMayBeSaved() {
        String image = "{\"id\":\"logo\",\"type\":\"image\",\"assetId\":\"" + ASSET + "\",\"widthMm\":40}";
        String text = "{\"id\":\"name\",\"type\":\"text\",\"content\":\"Cà phê A\"}";
        String drawing = "{\"id\":\"pen\",\"type\":\"drawing\",\"strokes\":[]}";

        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT", image + "," + text) + ","
                + surface("BACK", drawing))), BAG)).isNull();
        // A surface may be left out; the same element id on two surfaces is two elements.
        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT", text) + "," + surface("LEFT", text))),
                BAG)).isNull();
    }

    @Test
    void aLayoutOfAnotherTemplateOrVersionIsRefused() {
        assertThat(DesignDocumentRules.problem(parsed("[]"), BAG)).contains("JSON object");
        assertThat(DesignDocumentRules.problem(parsed(layout("").replace("\"schemaVersion\":1",
                "\"schemaVersion\":3")), BAG)).contains("schemaVersion");
        assertThat(DesignDocumentRules.problem(parsed(layout("").replace("\"schemaVersion\":1",
                "\"schemaVersion\":\"1\"")), BAG)).contains("schemaVersion");
        assertThat(DesignDocumentRules.problem(parsed(layout("").replace("BAG-4", "CUP-BODY")), BAG))
                .contains("template");
        assertThat(DesignDocumentRules.problem(parsed(layout("").replace("BAG-M", "BAG-L")), BAG))
                .contains("template");
        assertThat(DesignDocumentRules.problem(parsed(layout("").replace("\"surfaces\":{}", "\"surfaces\":[]")),
                BAG)).contains("surfaces");
        assertThat(DesignDocumentRules.problem(parsed(layout(surface("BODY", ""))), BAG))
                .contains("'BODY' is not a print area");
    }

    @Test
    void aSurfaceMustHoldIdentifiedTypedElementsAndAtMostTwoHundred() {
        assertThat(DesignDocumentRules.problem(parsed(layout("\"FRONT\":{\"background\":{\"kind\":\"none\"}}")), BAG))
                .contains("elements array");
        assertThat(DesignDocumentRules.problem(parsed(layout("\"FRONT\":{\"elements\":[]}")), BAG))
                .contains("background");
        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT", "{\"type\":\"text\"}"))), BAG))
                .contains("needs an id");
        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT", "{\"id\":\"\",\"type\":\"text\"}"))),
                BAG)).contains("needs an id");
        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT",
                "{\"id\":\"a\",\"type\":\"text\"},{\"id\":\"a\",\"type\":\"text\"}"))), BAG)).contains("used twice");
        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT", "{\"id\":\"a\",\"type\":\"video\"}"))),
                BAG)).contains("no known type");

        StringBuilder full = new StringBuilder();
        for (int i = 0; i < DesignDocumentRules.MAX_ELEMENTS_PER_SURFACE; i++) {
            full.append(i == 0 ? "" : ",").append("{\"id\":\"e").append(i).append("\",\"type\":\"text\"}");
        }
        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT", full.toString()))), BAG)).isNull();
        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT",
                full + ",{\"id\":\"last\",\"type\":\"text\"}"))), BAG)).contains("more than 200");
    }

    @Test
    void anImageMustBeOneUploadedIntoThisDesign() {
        String other = "{\"id\":\"logo\",\"type\":\"image\",\"assetId\":\"" + UUID.randomUUID() + "\"}";
        String none = "{\"id\":\"logo\",\"type\":\"image\"}";

        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT", other))), BAG))
                .contains("not uploaded into this design");
        assertThat(DesignDocumentRules.problem(parsed(layout(surface("FRONT", none))), BAG))
                .contains("not uploaded into this design");
    }

    @Test
    void aHostileNameIsCutShortInTheMessage() {
        String name = "X".repeat(39) + "😀" + "Y".repeat(5000);

        String problem = DesignDocumentRules.problem(parsed(layout(surface(name, ""))), BAG);

        assertThat(problem).hasSizeLessThan(120).contains("...");
        assertThat(problem.chars().noneMatch(c -> Character.isHighSurrogate((char) c))).isTrue();
    }

    @Test
    void onlyTheOwnerSeesADesignAndNobodyAnArchivedOne() {
        UUID owner = UUID.randomUUID();

        assertThatCode(() -> CustomerDesignRules.requireOwner(owner, owner, DesignStatus.APPROVED))
                .doesNotThrowAnyException();
        for (UUID actor : new UUID[] {UUID.randomUUID(), null}) {
            assertThatThrownBy(() -> CustomerDesignRules.requireOwner(actor, owner, DesignStatus.DRAFT))
                    .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        assertThatThrownBy(() -> CustomerDesignRules.requireOwner(owner, owner, DesignStatus.ARCHIVED))
                .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void onlyADraftChangesAndACustomerHoldsAtMostFiftyDrafts() {
        assertThatCode(() -> CustomerDesignRules.requireDraft(DesignStatus.DRAFT)).doesNotThrowAnyException();
        for (DesignStatus status : List.of(DesignStatus.PENDING_REVIEW, DesignStatus.APPROVED, DesignStatus.ARCHIVED)) {
            assertThatThrownBy(() -> CustomerDesignRules.requireDraft(status))
                    .extracting(ex -> ((BusinessException) ex).errorCode()).isEqualTo(ErrorCode.DESIGN_NOT_DRAFT);
        }

        assertThatCode(() -> CustomerDesignRules.requireRoomForDraft(49)).doesNotThrowAnyException();
        assertThatThrownBy(() -> CustomerDesignRules.requireRoomForDraft(50))
                .extracting(ex -> ((BusinessException) ex).errorCode())
                .isEqualTo(ErrorCode.DESIGN_DRAFT_LIMIT_REACHED);
    }

    @Test
    void theLayoutIsCheckedOnPlainValuesSoACallerBuiltOneWorksToo() {
        Map<String, Object> built = Map.of("schemaVersion", 1, "templateCode", "BAG-4", "sku", "BAG-M",
                "surfaces", Map.of("FRONT", Map.of("background", Map.of("kind", "none"), "elements", List.of())));

        assertThat(DesignDocumentRules.problem(built, BAG)).isNull();
    }
    // ---- schema version 2: the print block (design-3d-print plan §4.4, §10.1 V5) ----

    private static final String PRINT = "\"print\":{\"methodCode\":\"SCREEN\",\"layout\":\"ONE_SIDE\","
            + "\"underbase\":false,\"inks\":[{\"hex\":\"#1A1A1A\",\"name\":\"Black\"},"
            + "{\"hex\":\"#FFFFFF\",\"white\":true},{\"hex\":\"#D4AF37\",\"special\":true}]}";

    private static String v2(String print, String surfaces) {
        return "{\"schemaVersion\":2,\"templateCode\":\"BAG-4\",\"sku\":\"BAG-M\","
                + (print == null ? "" : print + ",") + "\"surfaces\":{" + surfaces + "}}";
    }

    private static String problemOf(String json) {
        return DesignDocumentRules.problem(parsed(json), BAG);
    }

    @Test
    void aVersionTwoLayoutStartsWithTheChoiceNoUnderbaseAndNoInks() {
        var choice = new DesignDocumentRules.PrintChoice("SCREEN", "TWO_SIDES");
        Map<String, Object> empty = DesignDocumentRules.empty(BAG, choice);

        assertThat(empty.get("schemaVersion")).isEqualTo(2);
        assertThat(DesignDocumentRules.problem(parsed(CanonicalJson.canonical(empty)), BAG)).isNull();
        assertThat(DesignDocumentRules.printChoice(empty)).isEqualTo(choice);
        assertThat(DesignDocumentRules.printBlock(empty).underbase()).isFalse();
        assertThat(DesignDocumentRules.printBlock(empty).inks()).isEmpty();
        // Version 1 has no choice: the draft's print columns stay null.
        assertThat(DesignDocumentRules.printChoice(DesignDocumentRules.empty(BAG))).isNull();
    }

    @Test
    void versionOneHasNoPrintBlockAndVersionTwoRequiresOne() {
        assertThat(problemOf(layout("").replace("\"surfaces\"", PRINT + ",\"surfaces\""))).contains("schemaVersion 1");
        assertThat(problemOf(v2(null, ""))).contains("needs a print block");
        assertThat(problemOf(v2(PRINT, ""))).isNull();
        assertThat(problemOf(v2(PRINT.replace("SCREEN", "screen"), ""))).contains("methodCode");
        assertThat(problemOf(v2(PRINT.replace("ONE_SIDE", "AROUND"), ""))).contains("print.layout");
        assertThat(problemOf(v2(PRINT.replace("\"underbase\":false,", ""), ""))).contains("underbase");
        assertThat(problemOf(v2(PRINT.replace("\"underbase\":false", "\"underbase\":\"no\""), "")))
                .contains("underbase");
    }

    @Test
    void anInkIsADistinctHexWithShortTextsAndBooleanFlags() {
        assertThat(problemOf(v2(PRINT.replace("#FFFFFF", "#ffffff"), ""))).isNull();
        assertThat(problemOf(v2(PRINT.replace("#FFFFFF", "#1a1a1a"), ""))).contains("listed twice");
        assertThat(problemOf(v2(PRINT.replace("#FFFFFF", "white"), ""))).contains("#RRGGBB");
        assertThat(problemOf(v2(PRINT.replace("\"Black\"", "\"" + "B".repeat(101) + "\""), ""))).contains("name");
        assertThat(problemOf(v2(PRINT.replace("\"white\":true", "\"white\":1"), ""))).contains("white");
        StringBuilder many = new StringBuilder();
        for (int i = 0; i <= DesignDocumentRules.MAX_INKS; i++) {
            many.append(i == 0 ? "" : ",").append(String.format("{\"hex\":\"#0000%02X\"}", i));
        }
        assertThat(problemOf(v2("\"print\":{\"methodCode\":\"SCREEN\",\"layout\":\"ONE_SIDE\",\"underbase\":false,"
                + "\"inks\":[" + many + "]}", ""))).contains("more than 32");
    }

    @Test
    void everyColourTheLayoutSetsIsOneOfItsInksUnlessTheElementIsHidden() {
        String text = "{\"id\":\"t\",\"type\":\"text\",\"content\":\"A\",\"color\":\"#1a1a1a\"}";
        String outlined = "{\"id\":\"t\",\"type\":\"text\",\"content\":\"A\",\"color\":\"#1A1A1A\","
                + "\"outline\":{\"color\":\"#FF0000\",\"widthMm\":0.5}}";
        String stroke = "{\"id\":\"d\",\"type\":\"drawing\",\"strokes\":[{\"mode\":\"draw\",\"color\":\"#FF0000\","
                + "\"sizeMm\":1,\"points\":[]},{\"mode\":\"erase\",\"sizeMm\":1,\"points\":[]}]}";
        String hidden = "{\"id\":\"h\",\"type\":\"text\",\"hidden\":true,\"content\":\"A\",\"color\":\"#00FF00\"}";

        assertThat(problemOf(v2(PRINT, surface("FRONT", text)))).isNull();
        assertThat(problemOf(v2(PRINT, surface("FRONT", outlined)))).contains("#FF0000");
        assertThat(problemOf(v2(PRINT, surface("FRONT", stroke)))).contains("#FF0000");
        assertThat(problemOf(v2(PRINT, surface("FRONT", stroke.replace("#FF0000", "#D4AF37"))))).isNull();
        assertThat(problemOf(v2(PRINT, surface("FRONT", hidden)))).isNull();
        assertThat(problemOf(v2(PRINT, surface("FRONT", text.replace(",\"color\":\"#1a1a1a\"", "")))))
                .contains("#RRGGBB");
        assertThat(problemOf(v2(PRINT, "\"FRONT\":{\"background\":{\"kind\":\"color\",\"color\":\"#00FF00\"},"
                + "\"elements\":[]}"))).contains("background");
        assertThat(problemOf(v2(PRINT, "\"FRONT\":{\"background\":{\"kind\":\"pattern\",\"patternId\":\"dots\","
                + "\"colors\":[\"#1A1A1A\",\"#00FF00\"]},\"elements\":[]}"))).contains("#00FF00");
        assertThat(problemOf(v2(PRINT, "\"FRONT\":{\"background\":{\"kind\":\"pattern\",\"patternId\":\"dots\","
                + "\"colors\":[\"#1A1A1A\",\"#FFFFFF\"]},\"elements\":[]}"))).isNull();
    }

    @Test
    void anImageDeclaresItsInksAndItsTone() {
        String image = "{\"id\":\"logo\",\"type\":\"image\",\"assetId\":\"" + ASSET + "\",\"inks\":[\"#1A1A1A\"],"
                + "\"tone\":\"flat\"}";

        assertThat(problemOf(v2(PRINT, surface("FRONT", image)))).isNull();
        assertThat(problemOf(v2(PRINT, surface("FRONT", image.replace("\"flat\"", "\"continuous\""))))).isNull();
        assertThat(problemOf(v2(PRINT, surface("FRONT", image.replace("\"flat\"", "\"photo\""))))).contains("tone");
        assertThat(problemOf(v2(PRINT, surface("FRONT", image.replace(",\"tone\":\"flat\"", ""))))).contains("tone");
        assertThat(problemOf(v2(PRINT, surface("FRONT", image.replace("#1A1A1A", "#00FF00"))))).contains("#00FF00");
        assertThat(problemOf(v2(PRINT, surface("FRONT", image.replace("[\"#1A1A1A\"]", "\"#1A1A1A\""))))).contains("inks");
        // Version 1 asks none of it.
        assertThat(problemOf(layout(surface("FRONT", "{\"id\":\"logo\",\"type\":\"image\",\"assetId\":\"" + ASSET
                + "\"}")))).isNull();
    }

    @Test
    void aCloneWithoutTheMethodGoesBackToVersionOneKeepingEverythingElse() {
        @SuppressWarnings("unchecked")
        Map<String, Object> document = (Map<String, Object>) parsed(v2(PRINT, surface("FRONT", "")));

        Map<String, Object> stripped = DesignDocumentRules.withoutPrintChoice(document);

        assertThat(stripped).doesNotContainKey("print").containsEntry("schemaVersion", 1)
                .containsEntry("surfaces", document.get("surfaces"));
        assertThat(DesignDocumentRules.problem(stripped, BAG)).isNull();
        assertThat(DesignDocumentRules.printChoice(stripped)).isNull();
    }

    /** Plan §11.3: taking a suggested method rewrites the print block, the inks and the underbase kept. */
    @Test
    @SuppressWarnings("unchecked")
    void anotherPrintChoiceKeepsTheInksAndTheUnderbase() {
        Map<String, Object> v2 = Map.of("schemaVersion", 2, "surfaces", Map.of(), "print", Map.of("methodCode",
                "SCREEN", "layout", "ONE_SIDE", "underbase", true, "inks", List.of(Map.of("hex", "#112233"))));
        Map<String, Object> chosen = DesignDocumentRules.withPrintChoice(v2,
                new DesignDocumentRules.PrintChoice("DIGITAL", "WRAP"));
        assertThat(DesignDocumentRules.printChoice(chosen)).isEqualTo(new DesignDocumentRules.PrintChoice("DIGITAL",
                "WRAP"));
        assertThat((Map<Object, Object>) chosen.get("print")).containsEntry("underbase", true)
                .containsEntry("inks", List.of(Map.of("hex", "#112233")));
        assertThat(chosen).containsEntry("surfaces", Map.of());

        Map<String, Object> v1 = DesignDocumentRules.withPrintChoice(Map.of("schemaVersion", 1, "surfaces", Map.of()),
                new DesignDocumentRules.PrintChoice("SCREEN", "ONE_SIDE"));
        assertThat(v1).containsEntry("schemaVersion", 2);
        assertThat((Map<Object, Object>) v1.get("print")).containsEntry("underbase", false).containsEntry("inks", List.of());
    }
}
