package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.stockflow.design.internal.domain.TextTemplate.Align;
import com.stockflow.design.internal.domain.TextTemplate.Outline;
import com.stockflow.design.internal.domain.TextTemplate.Part;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** What a text template must be before it is kept (kltn-docs 12 §4.13 step 48, BR-28). */
class TextTemplateRulesTest {

    private static final Part PLAIN = part("Cảm ơn", "mali", 24.0, true, true, Align.left, 0.0, 1.2, 0,
            new Outline(1, 0.6), 0.0, -6.5);

    private static Part part(String content, String font, Double size, boolean bold, boolean italic, Align align,
                             Double spacing, Double lineHeight, Integer slot, Outline outline, Double x, Double y) {
        return new Part(content, font, size, bold, italic, align, spacing, lineHeight, slot, outline, x, y);
    }

    private static List<String> problems(List<String> colours, List<Part> parts) {
        var checked = TextTemplateRules.check(new TextTemplate(colours, parts));
        assertThat(checked.template() == null).isEqualTo(!checked.problems().isEmpty());
        return checked.problems().stream().map(p -> p.field() + " " + p.code()).toList();
    }

    @Test
    @DisplayName("A template in order is kept, its colours in capitals and its fonts counted once")
    void keepsATemplate() {
        var checked = TextTemplateRules.check(new TextTemplate(List.of("#7a2e1d", "#1F4D3A"),
                List.of(PLAIN, PLAIN, part("QUÁN", "bungee", 4.0, false, false, Align.center, -0.2, 3.0, 1, null,
                        500.0, -500.0))));
        assertThat(checked.problems()).isEmpty();
        assertThat(checked.template().colours()).containsExactly("#7A2E1D", "#1F4D3A");
        assertThat(checked.template().fontCodes()).containsExactly("bungee", "mali");
    }

    static Stream<Arguments> wrongParts() {
        return Stream.of(
                Arguments.of("parts[0].content CONTENT", part(" \n", "mali", 24.0, false, false, Align.left, 0.0, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].content CONTENT", part("😀".repeat(501), "mali", 24.0, false, false, Align.left, 0.0, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].fontCode FONT", part("A", "comic", 24.0, true, true, Align.left, 0.0, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].fontCode FONT", part("A", null, 24.0, false, false, Align.left, 0.0, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].bold BOLD", part("A", "lobster", 24.0, true, false, Align.left, 0.0, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].italic ITALIC", part("A", "oswald", 24.0, true, true, Align.left, 0.0, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].align ALIGN", part("A", "mali", 24.0, false, false, null, 0.0, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].sizePt SIZE", part("A", "mali", 3.9, false, false, Align.left, 0.0, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].sizePt SIZE", part("A", "mali", Double.NaN, false, false, Align.left, 0.0, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].letterSpacingEm SPACING", part("A", "mali", 24.0, false, false, Align.left, 2.1, 1.2, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].lineHeight LINE_HEIGHT", part("A", "mali", 24.0, false, false, Align.left, 0.0, 0.4, 0, null, 0.0, 0.0)),
                Arguments.of("parts[0].xMm POSITION", part("A", "mali", 24.0, false, false, Align.left, 0.0, 1.2, 0, null, 501.0, 0.0)),
                Arguments.of("parts[0].yMm POSITION", part("A", "mali", 24.0, false, false, Align.left, 0.0, 1.2, 0, null, 0.0, null)),
                Arguments.of("parts[0].outline.widthMm OUTLINE", part("A", "mali", 24.0, false, false, Align.left, 0.0, 1.2, 0, new Outline(0, 0.0), 0.0, 0.0)),
                Arguments.of("parts[0].outline.slot SLOT", part("A", "mali", 24.0, false, false, Align.left, 0.0, 1.2, 0, new Outline(1, 1.0), 0.0, 0.0)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("wrongParts")
    void refusesAPart(String expected, Part part) {
        assertThat(problems(List.of("#111111"), List.of(part))).containsExactly(expected);
    }

    @Test
    @DisplayName("Between one and forty parts, one and six colours, each of them read, distinct and used")
    void refusesTheWhole() {
        Part one = part("A", "mali", 24.0, false, false, Align.left, 0.0, 1.2, 0, null, 0.0, 0.0);
        assertThat(problems(List.of("#111111"), List.of())).contains("parts PARTS");
        assertThat(problems(List.of("#111111"), Collections.nCopies(41, one))).containsExactly("parts PARTS");
        assertThat(problems(List.of("#111111"), Collections.nCopies(40, one))).isEmpty();
        assertThat(problems(List.of(), List.of(one))).containsExactly("parts[0].slot SLOT", "colours COLOURS");
        assertThat(problems(null, null)).containsExactly("parts PARTS", "colours COLOURS");
        List<String> seven = List.of("#000001", "#000002", "#000003", "#000004", "#000005", "#000006", "#000007");
        assertThat(problems(seven, List.of(one))).containsExactly("colours COLOURS");
        assertThat(problems(List.of("#111111", "#222222"), List.of(one))).containsExactly("colours[1] COLOUR_UNUSED");
        assertThat(problems(List.of("#aaaaaa", "#AAAAAA"), List.of(PLAIN))).containsExactly("colours[1] COLOUR_TWICE");
        assertThat(problems(new ArrayList<>(java.util.Arrays.asList("red", null)), List.of(PLAIN)))
                .containsExactly("colours[0] COLOUR", "colours[1] COLOUR");
    }
}
