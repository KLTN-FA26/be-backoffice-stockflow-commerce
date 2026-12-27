package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.stockflow.design.internal.domain.LibrarySample.Face;
import com.stockflow.design.internal.domain.LibrarySample.Family;
import com.stockflow.design.internal.domain.LibrarySample.Ink;
import com.stockflow.design.internal.domain.LibrarySample.LabelStyle;
import com.stockflow.design.internal.domain.LibrarySample.Layout;
import com.stockflow.design.internal.domain.LibrarySample.Piece;
import com.stockflow.design.internal.domain.LibrarySample.PieceRole;
import com.stockflow.design.internal.domain.LibrarySample.Room;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** What a finished sample must be before it is kept (kltn-docs 12 §4.13 steps 51-53, BR-30). */
class LibrarySampleRulesTest {

    private static final Room ROOM = new Room(0.7, 0.6, 2.6);
    private static final Map<String, Integer> COUNTS = Map.of("one", 1, "two", 2);

    /** A sample in the making: a label over a pattern of two colours, in order. */
    private static final class Draft {
        Layout layout = Layout.LABEL;
        Map<Family, Integer> placements = new EnumMap<>(Map.of(Family.CUP, 10));
        Map<Ink, String> colours = new EnumMap<>(Map.of(Ink.A, "#c8472f", Ink.B, "#27406B", Ink.C, "#E7A33A", Ink.D,
                "#1F5B49"));
        Face face = Face.slab;
        Ink nameInk = Ink.B;
        Ink lineInk = Ink.A;
        LabelStyle labelStyle = LabelStyle.ROUND;
        Ink labelFill = Ink.PAPER;
        Ink labelLine = Ink.B;
        boolean spaced;
        boolean saySmall;
        List<Piece> pieces = new ArrayList<>(List.of(drawn(PieceRole.GROUND)));

        LibrarySample sample() {
            return new LibrarySample(layout, placements, colours, face, nameInk, lineInk, labelStyle, labelFill,
                    labelLine, spaced, saySmall, pieces);
        }

        void lay(Layout layout, Piece... pieces) {
            this.layout = layout;
            this.pieces = Arrays.asList(pieces);
        }
    }

    private static Piece drawn(PieceRole role) {
        return new Piece(role, "Hình", List.of(Ink.A, Ink.PAPER), "two", 1000.0, 500.0,
                role == PieceRole.FRAME || role == PieceRole.RING ? ROOM : null, null);
    }

    private static Piece said(TextTemplate text, Ink... inks) {
        return new Piece(PieceRole.SAY, "Câu", List.of(inks), null, null, null, null, text);
    }

    private static TextTemplate words(String content) {
        return new TextTemplate(List.of("#7a2e1d"), List.of(new TextTemplate.Part(content, "mali", 24.0, false, false,
                TextTemplate.Align.center, 0.0, 1.2, 0, null, 0.0, 0.0)));
    }

    private static LibrarySampleRules.Checked check(Consumer<Draft> change) {
        Draft draft = new Draft();
        change.accept(draft);
        return LibrarySampleRules.check(draft.sample(), COUNTS);
    }

    static Stream<Arguments> inOrder() {
        return Stream.of(
                of("a label over a pattern", d -> { }),
                of("four frames for four shapes of product", d -> d.lay(Layout.LABEL, drawn(PieceRole.GROUND),
                        drawn(PieceRole.FRAME), drawn(PieceRole.FRAME), drawn(PieceRole.FRAME), drawn(PieceRole.FRAME),
                        drawn(PieceRole.SAY))),
                of("a wreath", d -> d.lay(Layout.RING, drawn(PieceRole.RING))),
                of("three drawings at the foot", d -> d.lay(Layout.STAND, drawn(PieceRole.STAND), drawn(PieceRole.STAND),
                        drawn(PieceRole.STAND), drawn(PieceRole.SAY))),
                of("two bands", d -> d.lay(Layout.BAND, drawn(PieceRole.BAND), drawn(PieceRole.GROUND))),
                of("words alone", d -> d.lay(Layout.WORDS)),
                of("words of the library", d -> d.lay(Layout.WORDS, said(words("Cảm ơn"), Ink.C))),
                of("white words on a deep label", d -> {
                    d.labelFill = Ink.A;
                    d.nameInk = Ink.PAPER;
                    d.lineInk = Ink.PAPER;
                }));
    }

    private static Arguments of(String label, Consumer<Draft> change) {
        return Arguments.of(Named.of(label, change));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inOrder")
    void keeps(Consumer<Draft> change) {
        var checked = check(change);
        assertThat(checked.problems()).isEmpty();
        assertThat(LibrarySampleRules.check(checked.sample(), COUNTS).sample())
                .as("a sample read and sent back is the same one").isEqualTo(checked.sample());
    }

    @Test
    @DisplayName("What a layout has no use for is dropped, colours are written one way")
    void tidies() {
        LibrarySample kept = check(d -> {
            d.lay(Layout.WORDS, new Piece(PieceRole.GROUND, " Nền ", List.of(Ink.A, Ink.B), "two", 1.0, 1.0, ROOM, null));
            d.spaced = true;
            d.saySmall = true;
            d.placements.put(Family.BAG, null);
        }).sample();
        assertThat(kept.labelStyle()).isNull();
        assertThat(kept.labelFill()).isNull();
        assertThat(kept.labelLine()).isNull();
        assertThat(kept.spaced()).isFalse();
        assertThat(kept.saySmall()).isFalse();
        assertThat(kept.pieces().getFirst().room()).isNull();
        assertThat(kept.pieces().getFirst().name()).isEqualTo("Nền");
        assertThat(kept.placements()).containsExactly(Map.entry(Family.CUP, 10));
        assertThat(kept.colours()).containsEntry(Ink.A, "#C8472F");
        assertThat(check(d -> {
            d.lay(Layout.STAND, drawn(PieceRole.STAND), drawn(PieceRole.SAY));
            d.spaced = true;
            d.saySmall = true;
        }).sample()).matches(LibrarySample::spaced).matches(LibrarySample::saySmall);
        assertThat(check(d -> {
            d.lay(Layout.WORDS, said(words("Cảm ơn"), Ink.C));
            d.saySmall = true;
        }).sample().saySmall()).as("only a drawing can be a small picture").isFalse();
    }

    static Stream<Arguments> wrong() {
        return Stream.of(
                wrong("layout LAYOUT", d -> d.layout = null),
                wrong("face FACE", d -> d.face = null),
                wrong("nameInk INK", d -> d.nameInk = null),
                wrong("lineInk INK", d -> d.lineInk = null),
                wrong("labelStyle LABEL_STYLE", d -> d.labelStyle = null),
                wrong("labelFill INK", d -> d.labelFill = null),
                wrong("labelLine INK", d -> d.labelLine = null),
                wrong("placements PLACEMENTS", d -> d.placements = null),
                wrong("placements.CUP PLACE", d -> d.placements.put(Family.CUP, 10_000)),
                wrong("placements.CUP PLACE", d -> d.placements.put(Family.CUP, -1)),
                wrong("colours.C COLOUR", d -> d.colours.put(Ink.C, "red")),
                wrong("colours.D COLOUR", d -> d.colours.remove(Ink.D)),
                wrong("nameInk WORDS_ON_WHITE", d -> d.nameInk = Ink.C),
                wrong("lineInk WORDS_ON_WHITE", d -> d.lineInk = Ink.PAPER),
                wrong("nameInk WORDS_ON_LABEL", d -> {
                    d.labelFill = Ink.A;
                    d.lineInk = Ink.PAPER;
                }),
                wrong("colours.B LETTERS_ON_WHITE", d -> {
                    d.colours.put(Ink.B, "#FFE08A");
                    d.nameInk = Ink.A;
                }),
                wrong("labelFill FRAME_ON_PAPER", d -> {
                    d.lay(Layout.LABEL, drawn(PieceRole.GROUND), drawn(PieceRole.FRAME));
                    d.labelFill = Ink.D;
                    d.nameInk = Ink.PAPER;
                    d.lineInk = Ink.PAPER;
                }),
                wrong("pieces NEEDS_GROUND", d -> d.pieces = null),
                wrong("pieces NEEDS_RING", d -> d.lay(Layout.RING)),
                wrong("pieces NEEDS_STAND", d -> d.lay(Layout.STAND)),
                wrong("pieces NEEDS_BAND", d -> d.lay(Layout.BAND, drawn(PieceRole.GROUND))),
                wrong("pieces[1].role TOO_MANY",
                        d -> d.lay(Layout.WORDS, drawn(PieceRole.GROUND), drawn(PieceRole.GROUND))),
                wrong("pieces[0].role ROLE", d -> d.lay(Layout.WORDS, drawn(PieceRole.RING))),
                wrong("pieces[0].role ROLE", d -> d.lay(Layout.WORDS, drawn(null))),
                wrong("pieces[0].name PIECE_NAME", d -> d.lay(Layout.WORDS, new Piece(PieceRole.GROUND, " ",
                        List.of(Ink.A), "one", 1.0, 1.0, null, null))),
                wrong("pieces[0].drawingKey DRAWING", d -> d.lay(Layout.WORDS, new Piece(PieceRole.GROUND, "Nền",
                        List.of(Ink.A), "gone", 1.0, 1.0, null, null))),
                wrong("pieces[0].drawingKey DRAWING", d -> d.lay(Layout.WORDS, new Piece(PieceRole.GROUND, "Nền",
                        List.of(Ink.A), null, null, null, null, null))),
                wrong("pieces[0].drawingKey DRAWING", d -> d.lay(Layout.WORDS, new Piece(PieceRole.SAY, "Cả hai",
                        List.of(Ink.A), "one", 1.0, 1.0, null, words("A")))),
                wrong("pieces[0].drawingKey DRAWING", d -> d.lay(Layout.WORDS, new Piece(PieceRole.GROUND, "Chữ",
                        List.of(Ink.A), null, null, null, null, words("A")))),
                wrong("pieces[0].inks INKS", d -> d.lay(Layout.WORDS, new Piece(PieceRole.GROUND, "Nền",
                        List.of(Ink.A), "two", 1.0, 1.0, null, null))),
                wrong("pieces[0].inks INKS", d -> d.lay(Layout.WORDS, new Piece(PieceRole.GROUND, "Nền",
                        Collections.singletonList(null), "one", 1.0, 1.0, null, null))),
                wrong("pieces[0].inks INKS", d -> d.lay(Layout.WORDS, said(words("A"), Ink.A, Ink.B))),
                wrong("pieces[0].text.parts[0].content CONTENT", d -> d.lay(Layout.WORDS, said(words(" "), Ink.A))),
                wrong("pieces[0].room ROOM", d -> d.lay(Layout.RING, room(null))),
                wrong("pieces[0].room ROOM", d -> d.lay(Layout.RING, room(new Room(1.1, 0.5, 2.0)))),
                wrong("pieces[0].room ROOM", d -> d.lay(Layout.RING, room(new Room(0.5, 0.05, 2.0)))),
                wrong("pieces[0].room ROOM", d -> d.lay(Layout.RING, room(new Room(0.5, 0.5, Double.NaN)))));
    }

    private static Piece room(Room room) {
        return new Piece(PieceRole.RING, "Vòng", List.of(Ink.A), "one", 1000.0, 1000.0, room, null);
    }

    private static Arguments wrong(String expected, Consumer<Draft> change) {
        return Arguments.of(expected, change);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("wrong")
    void refuses(String expected, Consumer<Draft> change) {
        var checked = check(change);
        assertThat(checked.sample()).isNull();
        assertThat(checked.problems().stream().map(p -> p.field() + " " + p.key().replaceFirst("^\\w+\\.", "")))
                .containsExactly(expected);
    }

    @Test
    @DisplayName("Everything wrong is said at once")
    void saysAll() {
        assertThat(LibrarySampleRules.check(new LibrarySample(null, null, null, null, null, null, null, null, null,
                false, false, null), Map.of()).problems()).extracting("field")
                .containsExactly("placements", "colours.A", "colours.B", "colours.C", "colours.D", "layout", "face",
                        "nameInk", "lineInk");
    }

    @Test
    @DisplayName("Contrast is WCAG's")
    void contrast() {
        assertThat(LibrarySampleRules.contrast("#000000", "#FFFFFF")).isCloseTo(21, within(1e-9));
        assertThat(LibrarySampleRules.contrast("#777777", "#FFFFFF")).isCloseTo(4.48, within(0.01));
        assertThat(LibrarySampleRules.contrast("#C8472F", "#C8472F")).isEqualTo(1);
    }
}
