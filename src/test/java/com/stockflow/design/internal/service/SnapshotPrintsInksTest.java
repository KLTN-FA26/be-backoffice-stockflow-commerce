package com.stockflow.design.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.design.api.DesignPrint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The inks a frozen layout declares (task 3.3) and the kind of product its frozen template describes, read tolerantly:
 * a layout drawn before inks were declared, a snapshot with no layout or template, or one that does not parse gives
 * none rather than holding a slip or an e-mail back.
 */
class SnapshotPrintsInksTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    @DisplayName("the inks of print.inks, in the layout's order, with their flags")
    void theInksOfTheLayout() {
        String layout = """
                {"schemaVersion":2,"print":{"methodCode":"SCREEN","layout":"ONE_SIDE","inks":[
                  {"hex":"#D82C35","name":"Đỏ","ref":"PMS 186 C","spot":true},
                  {"hex":"#FFFFFF","white":true,"special":true},
                  {"name":"no colour"}]}}""";

        assertThat(SnapshotPrintsService.inks(json, layout)).containsExactly(
                new DesignPrint.Ink("#D82C35", "Đỏ", "PMS 186 C", false, true, false),
                new DesignPrint.Ink("#FFFFFF", null, null, true, false, true));
    }

    @Test
    @DisplayName("an older layout, no layout, a blank or broken one: no inks")
    void olderLayoutsHaveNone() {
        assertThat(SnapshotPrintsService.inks(json, "{\"schemaVersion\":1,\"surfaces\":{}}")).isEmpty();
        assertThat(SnapshotPrintsService.inks(json, "{\"print\":{\"methodCode\":\"SCREEN\"}}")).isEmpty();
        assertThat(SnapshotPrintsService.inks(json, "{\"print\":{\"inks\":\"#000000\"}}")).isEmpty();
        assertThat(SnapshotPrintsService.inks(json, null)).isEmpty();
        assertThat(SnapshotPrintsService.inks(json, " ")).isEmpty();
        assertThat(SnapshotPrintsService.inks(json, "{not json")).isEmpty();
    }

    @Test
    @DisplayName("the kind of product of the frozen template; none for a snapshot without one or one not readable")
    void theKindOfTheFrozenTemplate() {
        assertThat(SnapshotPrintsService.modelKind(json, "{\"model\":{\"kind\":\"parametric-box\"}}"))
                .isEqualTo("parametric-box");
        assertThat(SnapshotPrintsService.modelKind(json, "{\"code\":\"CUP12\"}")).isNull();
        assertThat(SnapshotPrintsService.modelKind(json, null)).isNull();
        assertThat(SnapshotPrintsService.modelKind(json, " ")).isNull();
        assertThat(SnapshotPrintsService.modelKind(json, "{not json")).isNull();
    }

    @Test
    @DisplayName("the words of a layout are the box's own on a box, the common ones on anything else")
    void theWordsOfALayout() {
        assertThat(DesignPrint.layoutKey("parametric-box", "FULL_WRAP")).isEqualTo("print.layout.box.FULL_WRAP");
        assertThat(DesignPrint.layoutKey("parametric-bag", "FULL_WRAP")).isEqualTo("print.layout.FULL_WRAP");
        assertThat(DesignPrint.layoutKey(null, "ONE_SIDE")).isEqualTo("print.layout.ONE_SIDE");
    }

    @Test
    @DisplayName("an ink reads as one phrase: name, hex, reference, whichever it has")
    void aPhrase() {
        assertThat(new DesignPrint.Ink("#D82C35", "Đỏ", "PMS 186 C", false, true, false).phrase())
                .isEqualTo("Đỏ #D82C35 PMS 186 C");
        assertThat(new DesignPrint.Ink("#FFFFFF", null, null, true, false, false).phrase()).isEqualTo("#FFFFFF");
    }
}
