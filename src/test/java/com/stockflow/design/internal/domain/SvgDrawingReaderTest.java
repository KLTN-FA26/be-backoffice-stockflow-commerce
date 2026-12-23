package com.stockflow.design.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.stockflow.design.internal.domain.DrawingProblem.Code;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The library's SVG intake (kltn-docs 12 §4.13 step 44): outlines and colours read, everything else refused by name. */
class SvgDrawingReaderTest {

    private static final String RED_SQUARE = "<path fill='#FF0000' d='M0 0h100v100H0z'/>";

    private static String svg(String body) {
        return "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 100 100'>" + body + "</svg>";
    }

    private static SvgDrawingReader.Reading read(String svg, LibraryKind kind) {
        return SvgDrawingReader.read(svg.getBytes(StandardCharsets.UTF_8), kind);
    }

    private static LibraryDrawing drawing(String body) {
        SvgDrawingReader.Reading reading = read(svg(body), LibraryKind.BACKGROUND);
        assertThat(reading.problems()).isEmpty();
        return reading.drawing();
    }

    private static LibraryPath.Bounds bounds(LibraryDrawing drawing, int shape) {
        return LibraryPath.bounds(drawing.shapes().get(shape).d());
    }

    @Test
    void writesAbsoluteMoveLineCurveClose() {
        LibraryDrawing drawing = drawing("<path fill='red' d='m10 10h20v20H10z'/>");
        assertThat(drawing.width()).isEqualTo(1000);
        assertThat(drawing.shapes()).containsExactly(
                new LibraryDrawing.Shape(0, "nonzero", "M 100 100 L 300 100 L 300 300 L 100 300 Z"));
        assertThat(drawing.colours()).containsExactly("#FF0000");
    }

    @Test
    void turnsShapesAndTransformsIntoPaths() {
        LibraryDrawing drawing = drawing("<g transform='translate(5 5) scale(2)'>"
                + "<rect x='0' y='0' width='10' height='20' rx='2'/><circle cx='20' cy='10' r='5'/>"
                + "<ellipse cx='20' cy='30' rx='10' ry='5'/><polygon points='0,30 10,30 5,40'/></g>");
        assertThat(drawing.shapes()).hasSize(4);
        assertBounds(bounds(drawing, 0), 50, 50, 250, 450);
        assertBounds(bounds(drawing, 1), 350, 150, 550, 350);
        assertBounds(bounds(drawing, 2), 250, 550, 650, 750);
        assertBounds(bounds(drawing, 3), 50, 650, 250, 850);
    }

    @Test
    void turnsAStretchedAndRotatedShapeAsWell() {
        assertBounds(bounds(drawing("<rect x='-10' y='-10' width='20' height='20' "
                + "transform='matrix(1 0 0 1 50 50) rotate(45)'/>"), 0), 358.6, 358.6, 641.4, 641.4);
    }

    @Test
    void readsFillFromAttributeStyleAndClass() {
        LibraryDrawing drawing = drawing("<defs><style>.cls-1, .cls-2 { fill: #00FF00 } /* x */ .cls-2{fill:#00f;}"
                + "</style></defs><path fill='#111111' class='cls-1' d='M0 0h10v10H0z'/>"
                + "<path class='cls-2' d='M20 0h10v10H20z'/>"
                + "<path class='cls-2' style='fill:rgb(255, 0, 0);fill-rule:evenodd' d='M40 0h10v10H40z'/>");
        assertThat(drawing.shapes()).extracting(s -> drawing.colours().get(s.slot()))
                .containsExactly("#00FF00", "#0000FF", "#FF0000");
        assertThat(drawing.shapes().get(2).rule()).isEqualTo("evenodd");
    }

    @Test
    void aShapeWithNoFillIsBlackAndAnUnpaintedOneIsSkipped() {
        LibraryDrawing drawing = drawing("<path d='M0 0h10v10H0z'/><path fill='none' d='M0 0h50v50H0z'/>"
                + "<g display='none'><image href='x.png'/></g><path style='fill:transparent' d='M0 0h50v50H0z'/>");
        assertThat(drawing.colours()).containsExactly("#000000");
        assertThat(drawing.shapes()).hasSize(1);
    }

    @Test
    void ordersColoursByTheAreaThatShows() {
        LibraryDrawing drawing = drawing("<path fill='#FF0000' d='M0 0h100v100H0z'/>"
                + "<path fill='#0000FF' d='M0 0h95v95H0z'/>");
        assertThat(drawing.colours()).containsExactly("#0000FF", "#FF0000");
        assertThat(drawing.shapes()).extracting(LibraryDrawing.Shape::slot).containsExactly(1, 0);
    }

    @Test
    void anElementsFrameHugsItsInkAndABackgroundKeepsItsTile() {
        String wide = svg("<path d='M50 20h100v50H50z'/>");
        LibraryDrawing element = read(wide, LibraryKind.ELEMENT).drawing();
        assertThat(element.width()).isEqualTo(1000);
        assertThat(element.height()).isEqualTo(500);
        assertBounds(bounds(element, 0), 0, 0, 1000, 500);

        LibraryDrawing tile = read(wide, LibraryKind.BACKGROUND).drawing();
        assertThat(tile.width()).isEqualTo(1000);
        assertThat(tile.height()).isEqualTo(1000);
        assertBounds(bounds(tile, 0), 500, 200, 1500, 700);
    }

    @Test
    void acceptsAFigmaFrameClipAndAnUnusedGradient() {
        LibraryDrawing drawing = drawing("<g clip-path='url(#c)'>" + RED_SQUARE + "</g><defs><clipPath id='c'>"
                + "<rect width='100' height='100' fill='white'/></clipPath><linearGradient id='g'/></defs>");
        assertThat(drawing.colours()).containsExactly("#FF0000");
    }

    @Test
    void acceptsAnIllustratorFileWithADoctypeAndForeignMetadata() {
        String file = "<?xml version='1.0' encoding='utf-8'?><!DOCTYPE svg PUBLIC '-//W3C//DTD SVG 1.1//EN' "
                + "'http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd'><svg xmlns='http://www.w3.org/2000/svg' "
                + "xmlns:i='http://ns.adobe.com/i/' width='40mm' height='20mm'><i:pgf>x</i:pgf>"
                + "<title>t</title><path d='M0 0L40 0 40 20 0 20Z'/></svg>";
        SvgDrawingReader.Reading reading = read(file, LibraryKind.BACKGROUND);
        assertThat(reading.problems()).isEmpty();
        assertThat(reading.drawing().height()).isEqualTo(500);
    }

    static Stream<Arguments> refused() {
        String path = "d='M0 0h10v10H0z'";
        return Stream.of(
                Arguments.of(Code.NOT_SVG, "<html/>"),
                Arguments.of(Code.NOT_SVG, "not xml"),
                Arguments.of(Code.NO_SIZE, "<svg xmlns='http://www.w3.org/2000/svg'>" + RED_SQUARE + "</svg>"),
                Arguments.of(Code.STROKE, svg("<path " + path + " stroke='#000'/>")),
                Arguments.of(Code.STROKE, svg("<style>.a{stroke:#000}</style><g class='a'><path " + path + "/></g>")),
                Arguments.of(Code.GRADIENT, svg("<linearGradient id='g'/><path " + path + " fill='url(#g)'/>")),
                Arguments.of(Code.PATTERN, svg("<pattern id='g'/><path " + path + " fill='url(#g)'/>")),
                Arguments.of(Code.IMAGE, svg("<image href='a.png'/>")),
                Arguments.of(Code.TEXT, svg("<text>a</text>")),
                Arguments.of(Code.MASK, svg("<path " + path + " mask='url(#m)'/>")),
                Arguments.of(Code.CLIP, svg("<clipPath id='c'><circle r='5'/></clipPath><path " + path
                        + " clip-path='url(#c)'/>")),
                Arguments.of(Code.CLIP, svg("<clipPath id='c'><rect width='50' height='100'/></clipPath>"
                        + "<g clip-path='url(#c)'>" + RED_SQUARE + "</g>")),
                Arguments.of(Code.FILTER, svg("<path " + path + " filter='url(#f)'/>")),
                Arguments.of(Code.USE, svg("<use href='#a'/>")),
                Arguments.of(Code.OPACITY, svg("<g opacity='0.5'>" + RED_SQUARE + "</g>")),
                Arguments.of(Code.OPACITY, svg("<path " + path + " fill='#FF000080'/>")),
                Arguments.of(Code.OPACITY, svg("<path " + path + " fill='rgba(255,0,0,.4)'/>")),
                Arguments.of(Code.OPACITY, svg("<path " + path + " fill-opacity='50%'/>")),
                Arguments.of(Code.UNKNOWN_COLOUR, svg("<path " + path + " fill='var(--x)'/>")),
                Arguments.of(Code.NO_COLOUR, svg("<path " + path + " fill='none'/>")),
                Arguments.of(Code.NO_COLOUR, svg("")),
                Arguments.of(Code.BAD_PATH, svg("<path d='M0 0 X 5'/>")),
                Arguments.of(Code.BAD_PATH, svg("<path d='M0 0 L 1e999 5 5 5Z'/>")),
                Arguments.of(Code.TOO_MANY_COLOURS, svg("<path fill='#100000' " + path + "/><path fill='#200000' "
                        + path + "/><path fill='#300000' " + path + "/><path fill='#400000' " + path
                        + "/><path fill='#500000' " + path + "/>")));
    }

    @ParameterizedTest
    @MethodSource("refused")
    void refuses(Code code, String svg) {
        SvgDrawingReader.Reading reading = read(svg, LibraryKind.ELEMENT);
        assertThat(reading.drawing()).isNull();
        assertThat(reading.problems()).extracting(DrawingProblem::code).containsExactly(code);
    }

    @Test
    void namesEveryProblemOnce() {
        SvgDrawingReader.Reading reading = read(svg("<text>a</text><text>b</text><image/><path d='M0 0h1v1z' "
                + "stroke='red'/>"), LibraryKind.ELEMENT);
        assertThat(reading.problems()).extracting(DrawingProblem::code)
                .containsExactly(Code.TEXT, Code.IMAGE, Code.STROKE);
    }

    @Test
    void tellsHowManyColoursItFound() {
        StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 6; i++) {
            body.append("<path fill='#").append(i).append("00000' d='M0 0h10v10z'/>");
        }
        assertThat(read(svg(body.toString()), LibraryKind.ELEMENT).problems())
                .containsExactly(DrawingProblem.of(Code.TOO_MANY_COLOURS, "count", 6, "max", 4));
    }

    @ParameterizedTest
    @ValueSource(strings = {"stroke='none'", "stroke-width='2'", "stroke='#000' stroke-width='0'", "opacity='1'"})
    void acceptsAttributesThatPaintNothing(String attribute) {
        assertThat(drawing("<path fill='#FF0000' d='M0 0h10v10z' " + attribute + "/>").shapes()).hasSize(1);
    }

    @Test
    void theSameGeometryHasTheSameKeyWhateverItsColours() {
        LibraryDrawing red = drawing(RED_SQUARE);
        LibraryDrawing blue = drawing(RED_SQUARE.replace("#FF0000", "#0000FF"));
        assertThat(red.key()).matches("[0-9a-f]{64}").isEqualTo(blue.key());
        assertThat(drawing("<path d='M0 0h99v100H0z'/>").key()).isNotEqualTo(red.key());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mai-tet-li-xi", "ly-ca-phe"})
    void readsTheDrawnSamples(String name) throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/design-library/" + name + ".svg")) {
            SvgDrawingReader.Reading reading = SvgDrawingReader.read(in.readAllBytes(), LibraryKind.ELEMENT);
            assertThat(reading.problems()).isEmpty();
            assertThat(reading.drawing().colours()).hasSizeBetween(1, 4);
            assertThat(reading.drawing().shapes()).allSatisfy(s -> assertThat(LibraryPath.parse(s.d())).isNotEmpty());
        }
    }

    @Test
    @Timeout(10)
    void hostileInputEndsInAProblem() {
        List<String> hostile = List.of(
                svg("<g>".repeat(50_000) + RED_SQUARE + "</g>".repeat(50_000)),
                svg("<path d='M0 0 L " + "9".repeat(900_000) + " 1'/>"),
                svg("<path d='M0 0" + "l1 1".repeat(230_000) + "'/>"),
                svg("<path d='M0 0" + "a5 5 0 0110 0".repeat(70_000) + "'/>"),
                svg("<path d='M0 0h1v1z' fill='rgb(1" + " ".repeat(900_000) + "x)'/>"),
                svg("<style>" + ".a{".repeat(300_000) + "</style>" + RED_SQUARE + "<text/>"),
                "<!DOCTYPE svg [<!ENTITY a SYSTEM 'file:///etc/passwd'>]>" + svg("<text>&a;</text>"));
        assertThat(hostile).allSatisfy(svg -> {
            SvgDrawingReader.Reading reading = read(svg, LibraryKind.ELEMENT);
            assertThat(reading.drawing()).isNull();
            assertThat(reading.problems()).isNotEmpty();
        });
    }

    private static void assertBounds(LibraryPath.Bounds b, double minX, double minY, double maxX, double maxY) {
        assertThat(b.minX()).isCloseTo(minX, within(0.2));
        assertThat(b.minY()).isCloseTo(minY, within(0.2));
        assertThat(b.maxX()).isCloseTo(maxX, within(0.2));
        assertThat(b.maxY()).isCloseTo(maxY, within(0.2));
    }
}
