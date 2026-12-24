package com.stockflow.design.internal.domain;

import com.stockflow.design.internal.domain.ImageAnalysis.Format;
import com.stockflow.design.internal.domain.ImageAnalysis.Outcome;
import com.stockflow.design.internal.domain.ImageAnalysis.UnsureReason;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.QuadCurve2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import java.util.Random;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The coarse image analysis on images drawn here, so every case is known exactly: a flat logo, anti-aliased strokes
 * that stand for type, a gradient, a noisy photo-like picture, a transparent PNG, the odd inputs that must end as
 * "unsure", and SVG markup - including the parser's refusal to reach outside the file.
 */
class ImageAnalyserTest {

    private static final Color RED = new Color(0xD8, 0x2C, 0x35);
    private static final Color NAVY = new Color(0x1B, 0x2A, 0x6B);

    private static final String WEBP_LOSSLESS = "UklGRvIBAABXRUJQVlA4TOUBAAAvV8KVAM/BoJEkRZf3rxEtME49iWDQSJKi8+/ppZAH/oUrBm0jORr+0I7J"
                    + "6QCUL+P5rwPu8QEiXUDs8cksyOSIz9XAHp+Cq+mPBQgoqNfpzB+RWZms7wMIIAoMiH5fzvoBkQmc9UsznBuY"
                    + "nF0FxPa/fqfBVVUtAyA5kqRIqmFmZmbuHqj9/99mOrW3WPCI/k+Aw//4H//jf/yP//E//sf/+B//43/8j//x"
                    + "P/7H//gf/+N//I//8T/+x//4H//jf/yP//E//sf/+B//43/8j//x//+Av741/sN/+A//4T/8h//wH2v4v2u6"
                    + "Nd1cns/LZtJMKUlpHvo3w1lRRRL9l//w2YtLSHHvI1zlBKR68ZEeK/JRvPiIj1nxiO985NuEdvS9YVs6Si+L"
                    + "W1Y55t50IBzp0CZI6UbLGzd0Y2o11o2N1Uo3rlZn3XhY3X8fuVqddWNjtdKNidVIN5pWNd1IBjZBUjfczGbi"
                    + "hLP4tHgUlMP1LLpOOuOr6JYx7XDZQ1SnvFPPyjGaQ9npZ2YRxTLrFDTWDj55dGJORLOD4J1gXHBCmmyM1ufH"
                    + "47we1pMO/+N//I//8T/+x//4H//jf/yP//E//sf/+B//43/8j//xP/7H//gf/+N//I//8T/+x//4H//j/1/b"
                    + "AQA=";
    private static final String WEBP_LOSSY = "UklGRjQEAABXRUJQVlA4ICgEAABQWQCdASpYAlgCPrVarVCnJiSioJnoAOAWiWlu4XdhHe7z3O29556yi8h1"
                    + "c02eQEnwRsQVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi"
                    + "8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXi"
                    + "Co57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QV"
                    + "HPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo5"
                    + "7Yi8QVHPbEXiCo57Yi8QVHPbEXiCo5RgB++PnnzoREcDbYi8QVHPbEXiCo57WjsT7qeHAuvL89sReIKjntiL"
                    + "xBT1YuoWPyNIy8vz2xF4gqOe2IvEAnZI2D4cC68vz2xF4gqOe2IvEFPQCYwj4wDVkXRfR1jwVWExKM22IvEF"
                    + "Rz2xF4gqOe2MH980gAJHGlqZfiCo57Yi8QVHPbEXiCo5RJjZnIGkKGcF2yXDoBxF4gqOe2IvEFRz2xF4gru+"
                    + "u6s5yCNiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiC"
                    + "o57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVH"
                    + "PbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57"
                    + "Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QVHPbEXiCo57Yi8QTYAA/v/MsnHGAAAAAAAA"
                    + "AAAAAAAAAABR+FJgu2/xHRrtfcbynvMtKjnfAcIAeIQ/C/fIWO/yqKBmU/20E/jn9PB87N6yqaH0wVpfVS19"
                    + "Hk/DKkpG7Ba8s6ANzj26Le40FJqF7jkCYk++ZvWPTbmc06xh/wsxPp6/Tm6+ZH3jfGW/CF7CezM9Og9P/t7L"
                    + "Tsp9cGbng0ULMAQngww4aqXdEGu3ShyFIFf+QoF+rf/8sfp/qNf5tTwTQc/36+M7SaPtDqSDJ5H8xvicZi1m"
                    + "Rord3/gfU8zsc7JTI/U7uizFK8X3GD77tkqq/WtXZhcqDv9h0IBofaSifHnN2XCs4oFkoPdITPKMY8Nz5QkT"
                    + "G6x4KiyqycRimJKQpNK6MtmDCU4P8LKfGW7SWQUCwP3BliAsaCIl6wvMQ5miJOzuuwSqN+abZDR45YEAAAAA"
                    + "AAAAAAAAAAAAAAAAAA==";

    // ----- raster: flat, anti-aliased, continuous -----------------------------------------------------------------

    @Test
    void aFlatTwoColourLogoIsTwoInksAndFlat() {
        byte[] png = png(800, 600, BufferedImage.TYPE_INT_RGB, g -> {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 800, 600);
            g.setColor(RED);
            g.fillRect(200, 150, 400, 300);
        });

        ImageAnalysis analysis = ImageAnalyser.analyse(png);

        assertThat(analysis.outcome()).isEqualTo(Outcome.ANALYSED);
        assertThat(analysis.format()).isEqualTo(Format.PNG);
        assertThat(analysis.widthPx()).isEqualTo(800);
        assertThat(analysis.heightPx()).isEqualTo(600);
        assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
        assertThat(analysis.colourCount()).isEqualTo(2);
        assertThat(analysis.dominantColours()).containsExactlyInAnyOrder("#FFFFFF", "#D82C35");
        assertThat(analysis.nearWhite()).isTrue();
        assertThat(analysis.whiteBackground()).isTrue();
        assertThat(analysis.transparent()).isFalse();
    }

    @Test
    void antiAliasedStrokesAreTheirInksNotTheirEdges() {
        byte[] png = png(1200, 500, BufferedImage.TYPE_INT_RGB, g -> {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 1200, 500);
            g.setColor(NAVY);
            // Letter-like strokes of several weights, curves and diagonals: what type's anti-aliasing looks like.
            for (int i = 0; i < 12; i++) {
                g.setStroke(new BasicStroke(6 + (i % 4) * 4, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                int x = 60 + i * 90;
                g.draw(new QuadCurve2D.Double(x, 400, x + 40, 60 + (i % 3) * 30, x + 70, 400));
                g.drawLine(x + 5, 250, x + 65, 230 + (i % 5) * 7);
            }
            g.fill(new Ellipse2D.Double(500, 380, 90, 70));
        });

        ImageAnalysis analysis = ImageAnalyser.analyse(png);

        assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
        assertThat(analysis.colourCount()).isEqualTo(2);
        assertThat(analysis.dominantColours()).first().isEqualTo("#FFFFFF");
    }

    @Test
    void denseThinAntiAliasedStrokesLikeSmallTypeStayTwoInks() {
        byte[] png = png(400, 300, BufferedImage.TYPE_INT_RGB, g -> {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 400, 300);
            g.setColor(RED);
            g.setStroke(new BasicStroke(2.5f));
            for (int row = 0; row < 10; row++) {
                for (int i = 0; i < 30; i++) {
                    int x = 10 + i * 13;
                    int y = 20 + row * 28;
                    g.draw(new QuadCurve2D.Double(x, y + 16, x + 4, y - 4 + (i % 3) * 3, x + 9, y + 16));
                }
            }
        });

        ImageAnalysis analysis = ImageAnalyser.analyse(png);

        assertThat(analysis.colourCount()).isEqualTo(2);
        assertThat(analysis.tone()).isNotEqualTo(ImageTone.CONTINUOUS);
    }

    @Test
    void threeFlatColoursWithAntiAliasedBordersAreThreeInks() {
        byte[] png = png(900, 600, BufferedImage.TYPE_INT_RGB, g -> {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 900, 600);
            g.setColor(RED);
            g.fill(new Ellipse2D.Double(80, 80, 400, 400));
            g.setColor(NAVY);
            g.fill(new Ellipse2D.Double(380, 160, 420, 380));
        });

        ImageAnalysis analysis = ImageAnalyser.analyse(png);

        assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
        assertThat(analysis.colourCount()).isEqualTo(3);
    }

    @Test
    void aGradientIsContinuous() {
        byte[] png = png(800, 400, BufferedImage.TYPE_INT_RGB, g -> {
            g.setPaint(new GradientPaint(0, 0, RED, 800, 0, NAVY));
            g.fillRect(0, 0, 800, 400);
        });

        assertThat(ImageAnalyser.analyse(png).tone()).isEqualTo(ImageTone.CONTINUOUS);
    }

    @Test
    void aGreyRampIsContinuous() {
        byte[] png = png(600, 300, BufferedImage.TYPE_INT_RGB, g -> {
            g.setPaint(new GradientPaint(0, 0, Color.BLACK, 0, 300, Color.WHITE));
            g.fillRect(0, 0, 600, 300);
        });

        assertThat(ImageAnalyser.analyse(png).tone()).isEqualTo(ImageTone.CONTINUOUS);
    }

    @Test
    void aNoisyPhotoLikePictureIsContinuous() {
        BufferedImage image = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(42);
        for (int y = 0; y < 480; y++) {
            for (int x = 0; x < 640; x++) {
                int r = clamp(60 + x / 4 + random.nextInt(41) - 20);
                int g = clamp(90 + y / 3 + random.nextInt(41) - 20);
                int b = clamp(140 + (int) (60 * Math.sin(x / 40.0)) + random.nextInt(41) - 20);
                image.setRGB(x, y, (r << 16) | (g << 8) | b);
            }
        }

        ImageAnalysis analysis = ImageAnalyser.analyse(write(image, "png"));

        assertThat(analysis.outcome()).isEqualTo(Outcome.ANALYSED);
        assertThat(analysis.tone()).isEqualTo(ImageTone.CONTINUOUS);
    }

    @Test
    void aFlatLogoSavedAsJpegIsNotContinuous() {
        BufferedImage image = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 800, 600);
        g.setColor(RED);
        g.fillRect(150, 100, 500, 400);
        g.dispose();

        ImageAnalysis analysis = ImageAnalyser.analyse(jpeg(image, 0.9f));

        assertThat(analysis.format()).isEqualTo(Format.JPEG);
        assertThat(analysis.tone()).isNotEqualTo(ImageTone.CONTINUOUS);
        assertThat(analysis.colourCount()).isEqualTo(2);
    }

    // ----- a small subject on a large ground ------------------------------------------------------------------------

    /** A logo a hundredth of its sheet: every colour of it is under 1 % of the image, and each is a plate. */
    @Test
    void aSmallLogoOnALargeWhiteSheetHasAllItsColours() {
        for (int size : new int[] {600, 240, 120, 60}) {
            ImageAnalysis analysis = ImageAnalyser.analyse(png(1200, 1200, BufferedImage.TYPE_INT_RGB,
                    g -> smallLogo(g, size, Color.WHITE)));

            assertThat(analysis.dominantColours()).as(size + " px").containsExactlyInAnyOrder("#FFFFFF", "#D82C35",
                    "#1B2A6B", "#1F8A4C");
            assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
            assertThat(analysis.whiteBackground()).isTrue();
        }
    }

    @Test
    void theSameLogoSavedAsAPoorJpegHasNoMoreColours() {
        for (float quality : new float[] {0.9f, 0.7f, 0.5f, 0.3f}) {
            BufferedImage image = new BufferedImage(1200, 1200, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = image.createGraphics();
            smallLogo(g, 300, Color.WHITE);
            g.dispose();

            ImageAnalysis analysis = ImageAnalyser.analyse(jpeg(image, quality));

            assertThat(analysis.colourCount()).as("quality " + quality).isEqualTo(4);
            // Heavy compression may leave the tone open ("an estimate"); it must not make a photo of a logo.
            assertThat(analysis.tone()).isNotEqualTo(ImageTone.CONTINUOUS);
        }
    }

    @Test
    void aGroundOfAnotherColourIsAnInkAndNotWhite() {
        ImageAnalysis analysis = ImageAnalyser.analyse(png(1200, 1200, BufferedImage.TYPE_INT_RGB,
                g -> smallLogo(g, 120, new Color(0xF2, 0xB7, 0x05))));

        assertThat(analysis.dominantColours()).containsExactlyInAnyOrder("#F2B705", "#D82C35", "#1B2A6B", "#1F8A4C");
        assertThat(analysis.whiteBackground()).isFalse();
        assertThat(analysis.nearWhite()).isFalse();
    }

    /** White type inside a red shape on a transparent canvas: white is one of the inks, and there is no white ground. */
    @Test
    void whiteInsideATransparentLogoIsAnInkButNoGround() {
        ImageAnalysis analysis = ImageAnalyser.analyse(png(1200, 1200, BufferedImage.TYPE_INT_ARGB, g -> {
            g.setColor(RED);
            g.fillRect(500, 500, 200, 200);
            g.setColor(Color.WHITE);
            g.fillRect(560, 560, 80, 12);
        }));

        assertThat(analysis.dominantColours()).containsExactly("#D82C35", "#FFFFFF");
        assertThat(analysis.transparent()).isTrue();
        assertThat(analysis.nearWhite()).isTrue();
        assertThat(analysis.whiteBackground()).isFalse();
    }

    @Test
    void aBlankWhiteImageIsOneWhite() {
        ImageAnalysis analysis = ImageAnalyser.analyse(png(1200, 1200, BufferedImage.TYPE_INT_RGB, g -> {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 1200, 1200);
        }));

        assertThat(analysis.dominantColours()).containsExactly("#FFFFFF");
        assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
    }

    /** Close up a gradient's steps are finer than from afar: it must stay one however little of the sheet it fills. */
    @Test
    void aSmallGradientOnAWhiteSheetIsContinuous() {
        for (int size : new int[] {900, 400, 200}) {
            ImageAnalysis analysis = ImageAnalyser.analyse(png(1200, 1200, BufferedImage.TYPE_INT_RGB, g -> {
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, 1200, 1200);
                int at = (1200 - size) / 2;
                g.setPaint(new GradientPaint(at, at, RED, at + size, at + size, NAVY));
                g.fill(new Ellipse2D.Double(at, at, size, size));
            }));

            assertThat(analysis.tone()).as(size + " px").isEqualTo(ImageTone.CONTINUOUS);
        }
    }

    /** No method prints more than twelve inks: such an image prints as a picture or not at all. */
    @Test
    void moreFlatColoursThanAnyMethodPrintsIsContinuous() {
        ImageAnalysis analysis = ImageAnalyser.analyse(png(1200, 300, BufferedImage.TYPE_INT_RGB, g -> {
            for (int i = 0; i < 15; i++) {
                g.setColor(new Color(i % 3 * 120, i / 3 % 3 * 120, i / 9 * 120));
                g.fillRect(i * 80, 0, 80, 300);
            }
        }));

        assertThat(analysis.tone()).isEqualTo(ImageTone.CONTINUOUS);
    }

    // ----- other encodings -----------------------------------------------------------------------------------------

    /** The small red and navy logo on white of the tests above, 600 px, as sharp writes it: lossless, then quality 60. */
    @Test
    void aWebpIsReadLikeAnyOtherImage() {
        for (String file : new String[] {WEBP_LOSSLESS, WEBP_LOSSY}) {
            ImageAnalysis analysis = ImageAnalyser.analyse(Base64.getDecoder().decode(file));

            assertThat(analysis.format()).isEqualTo(Format.WEBP);
            assertThat(analysis.widthPx()).isEqualTo(600);
            assertThat(analysis.colourCount()).isEqualTo(3);
            assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
            assertThat(analysis.whiteBackground()).isTrue();
        }
    }

    /** A mid grey is what the browser shows, not the paler one Java's conversion from linear light makes of it. */
    @Test
    void aGreyscaleImageKeepsItsGrey() {
        ImageAnalysis analysis = ImageAnalyser.analyse(greyPng(400, 0x60));

        assertThat(analysis.dominantColours()).containsExactly("#606060");
    }

    /** As Adobe's programs and the print trade write it: an Adobe marker, and the inks stored inverted. */
    @Test
    void aCmykJpegIsReadByItsInks() throws IOException {
        WritableRaster inks = Raster.createInterleavedRaster(DataBuffer.TYPE_BYTE, 400, 400, 4, null);
        for (int y = 0; y < 400; y++) {
            for (int x = 0; x < 400; x++) {
                // Full magenta and yellow on the left, half black on the right.
                inks.setPixel(x, y, x < 200 ? new int[] {255, 0, 0, 255}
                        : new int[] {255, 255, 255, 127});
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (var stream = new MemoryCacheImageOutputStream(out)) {
            writer.setOutput(stream);
            writer.write(null, new IIOImage(inks, null, null), null);
        } finally {
            writer.dispose();
        }

        byte[] plain = out.toByteArray();
        byte[] adobe = {(byte) 0xFF, (byte) 0xEE, 0, 14, 'A', 'd', 'o', 'b', 'e', 0, 100, 0, 0, 0, 0, 0};
        byte[] jpeg = ByteBuffer.allocate(plain.length + adobe.length).put(plain, 0, 2).put(adobe)
                .put(plain, 2, plain.length - 2).array();

        ImageAnalysis analysis = ImageAnalyser.analyse(jpeg);

        assertThat(analysis.colourCount()).isEqualTo(2);
        assertThat(analysis.dominantColours()).allMatch(hex -> close(hex, "#FF0000") || close(hex, "#7F7F7F"));
    }

    // ----- transparency, white -------------------------------------------------------------------------------------

    @Test
    void aTransparentPngIsTransparentAndItsClearPixelsAreNoInk() {
        byte[] png = png(600, 600, BufferedImage.TYPE_INT_ARGB, g -> {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(0x2E, 0x8B, 0x57));
            g.fill(new Ellipse2D.Double(100, 100, 400, 400));
        });

        ImageAnalysis analysis = ImageAnalyser.analyse(png);

        assertThat(analysis.transparent()).isTrue();
        assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
        assertThat(analysis.colourCount()).isEqualTo(1);
        assertThat(analysis.dominantColours()).containsExactly("#2E8B57");
        assertThat(analysis.nearWhite()).isFalse();
    }

    @Test
    void aFullyTransparentImagePaintsNothing() {
        byte[] png = png(100, 100, BufferedImage.TYPE_INT_ARGB, g -> { });

        ImageAnalysis analysis = ImageAnalyser.analyse(png);

        assertThat(analysis.outcome()).isEqualTo(Outcome.UNSURE);
        assertThat(analysis.reason()).isEqualTo(UnsureReason.NOTHING_PAINTED);
    }

    // ----- bounds and odd inputs -----------------------------------------------------------------------------------

    @Test
    void aTinyImageIsTooSmallToJudge() {
        byte[] png = png(8, 8, BufferedImage.TYPE_INT_RGB, g -> {
            g.setColor(RED);
            g.fillRect(0, 0, 8, 8);
        });

        ImageAnalysis analysis = ImageAnalyser.analyse(png);

        assertThat(analysis.outcome()).isEqualTo(Outcome.UNSURE);
        assertThat(analysis.reason()).isEqualTo(UnsureReason.TOO_SMALL);
        assertThat(analysis.tone()).isEqualTo(ImageTone.UNSURE);
        assertThat(analysis.colourCount()).isZero();
    }

    @Test
    void aHeaderClaimingTooManyPixelsIsNotDecoded() {
        // 30,000 x 30,000 claimed in a few dozen bytes: refused from the header, before a single row is inflated.
        ImageAnalysis analysis = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> ImageAnalyser.analyse(pngHeaderOnly(30_000, 30_000)));

        assertThat(analysis.outcome()).isEqualTo(Outcome.UNSURE);
        assertThat(analysis.reason()).isEqualTo(UnsureReason.TOO_MANY_PIXELS);
        assertThat(analysis.widthPx()).isEqualTo(30_000);
    }

    @Test
    void moreBytesThanTheLimitAreNotRead() {
        byte[] content = new byte[ImageAnalyser.MAX_BYTES + 1];
        content[0] = (byte) 0xFF;
        content[1] = (byte) 0xD8;
        content[2] = (byte) 0xFF;

        ImageAnalysis analysis = ImageAnalyser.analyse(content);

        assertThat(analysis.reason()).isEqualTo(UnsureReason.TOO_LARGE);
        assertThat(analysis.format()).isEqualTo(Format.JPEG);
    }

    @Test
    void aLargeImageIsAnalysedDownscaledAndReportsItsSourceSize() {
        byte[] png = png(4000, 3000, BufferedImage.TYPE_INT_RGB, g -> {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 4000, 3000);
            g.setColor(NAVY);
            g.fillRect(1000, 1000, 2000, 1000);
        });

        ImageAnalysis analysis = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> ImageAnalyser.analyse(png));

        assertThat(analysis.widthPx()).isEqualTo(4000);
        assertThat(analysis.heightPx()).isEqualTo(3000);
        assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
        assertThat(analysis.colourCount()).isEqualTo(2);
    }

    @Test
    void oddBytesEndAsUnsureNeverAsAnException() {
        byte[] png = png(200, 200, BufferedImage.TYPE_INT_RGB, g -> g.fillRect(0, 0, 50, 50));
        byte[] truncated = Arrays.copyOf(png, 60);
        byte[] webp = "RIFF\0\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1);

        assertThat(ImageAnalyser.analyse(truncated).reason()).isEqualTo(UnsureReason.UNREADABLE);
        assertThat(ImageAnalyser.analyse(webp).reason()).isEqualTo(UnsureReason.UNREADABLE);
        assertThat(ImageAnalyser.analyse("hello".getBytes(StandardCharsets.UTF_8)).reason())
                .isEqualTo(UnsureReason.UNSUPPORTED_FORMAT);
        assertThat(ImageAnalyser.analyse(new byte[0]).reason()).isEqualTo(UnsureReason.UNREADABLE);
        assertThat(ImageAnalyser.analyse(null).reason()).isEqualTo(UnsureReason.UNREADABLE);
    }

    @Test
    void theSameBytesGiveTheSameAnswer() {
        BufferedImage image = new BufferedImage(500, 500, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(7);
        for (int y = 0; y < 500; y++) {
            for (int x = 0; x < 500; x++) {
                image.setRGB(x, y, random.nextInt(0xFFFFFF));
            }
        }
        byte[] png = write(image, "png");

        assertThat(ImageAnalyser.analyse(png)).isEqualTo(ImageAnalyser.analyse(png));
    }

    // ----- SVG -----------------------------------------------------------------------------------------------------

    @Test
    void anSvgWithThreeFillsIsThreeSureInks() {
        String svg = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd">
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 100">
                  <rect width="100" height="40" fill="#D82C35"/>
                  <circle cx="50" cy="70" r="20" style="fill:#1b2a6b;stroke:none"/>
                  <path d="M0 90 L100 90" fill="rgb(255, 215, 0)" stroke="none"/>
                  <g fill="#D82C35"><rect x="10" y="10" width="5" height="5"/></g>
                  <clipPath id="c"><rect width="10" height="10" fill="#00FF00"/></clipPath>
                </svg>""";

        ImageAnalysis analysis = ImageAnalyser.analyse(svg.getBytes(StandardCharsets.UTF_8));

        assertThat(analysis.format()).isEqualTo(Format.SVG);
        assertThat(analysis.outcome()).isEqualTo(Outcome.ANALYSED);
        assertThat(analysis.tone()).isEqualTo(ImageTone.FLAT);
        assertThat(analysis.colourCount()).isEqualTo(3);
        assertThat(analysis.dominantColours()).containsExactly("#D82C35", "#1B2A6B", "#FFD700");
        assertThat(analysis.transparent()).isTrue();
        assertThat(analysis.nearWhite()).isFalse();
    }

    @Test
    void anSvgShapeWithNoFillIsBlackAndStylesheetColoursCount() {
        String svg = """
                <svg xmlns="http://www.w3.org/2000/svg">
                  <style>.a { fill: #ffffff; } .b{stroke:navy}</style>
                  <rect class="a" width="10" height="10"/>
                  <path d="M0 0 L5 5"/>
                </svg>""";

        ImageAnalysis analysis = ImageAnalyser.analyse(svg.getBytes(StandardCharsets.UTF_8));

        assertThat(analysis.colourCount()).isEqualTo(3);
        assertThat(analysis.dominantColours()).containsExactlyInAnyOrder("#FFFFFF", "#000080", "#000000");
        assertThat(analysis.nearWhite()).isTrue();
    }

    @Test
    void anSvgGradientIsContinuousAndAnEmbeddedRasterUnsure() {
        String gradient = """
                <svg xmlns="http://www.w3.org/2000/svg">
                  <defs><linearGradient id="g"><stop offset="0" stop-color="#f00"/><stop offset="1" stop-color="#00f"/>
                  </linearGradient></defs>
                  <rect width="10" height="10" fill="url(#g)"/>
                </svg>""";
        String raster = """
                <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink">
                  <rect width="10" height="10" fill="#f00"/>
                  <image width="10" height="10" xlink:href="data:image/png;base64,AAAA"/>
                </svg>""";

        assertThat(ImageAnalyser.analyse(gradient.getBytes(StandardCharsets.UTF_8)).tone())
                .isEqualTo(ImageTone.CONTINUOUS);
        assertThat(ImageAnalyser.analyse(raster.getBytes(StandardCharsets.UTF_8)).tone())
                .isEqualTo(ImageTone.UNSURE);
    }

    @Test
    void anSvgNeverResolvesAnExternalEntity(@TempDir Path dir) throws IOException {
        Path secret = Files.writeString(dir.resolve("secret.txt"), "#123456");
        String svg = """
                <?xml version="1.0"?>
                <!DOCTYPE svg [ <!ENTITY leak SYSTEM "%s"> ]>
                <svg xmlns="http://www.w3.org/2000/svg"><rect fill="#ff0000"/><rect fill="&leak;"/></svg>"""
                .formatted(secret.toUri());

        ImageAnalysis analysis = ImageAnalyser.analyse(svg.getBytes(StandardCharsets.UTF_8));

        assertThat(analysis.dominantColours()).doesNotContain("#123456");
    }

    @Test
    void anSvgEntityBombEndsQuickly() {
        StringBuilder svg = new StringBuilder("<?xml version=\"1.0\"?><!DOCTYPE svg [<!ENTITY l0 \"lol\">");
        for (int i = 1; i <= 12; i++) {
            svg.append("<!ENTITY l").append(i).append(" \"")
                    .append(("&l" + (i - 1) + ";").repeat(10)).append("\">");
        }
        svg.append("]><svg xmlns=\"http://www.w3.org/2000/svg\"><text fill=\"#f00\">&l12;</text></svg>");

        ImageAnalysis analysis = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> ImageAnalyser.analyse(svg.toString().getBytes(StandardCharsets.UTF_8)));

        // Entity references are kept unexpanded (and JAXP's secure processing caps any expansion): whichever ends
        // it, the bomb never goes off and nothing in it is mistaken for an ink.
        assertThat(analysis.colourCount()).isLessThanOrEqualTo(1);
    }

    @Test
    void anSvgThatIsNotWellFormedOrPaintsNothingIsUnsure() {
        assertThat(ImageAnalyser.analyse("<svg><rect".getBytes(StandardCharsets.UTF_8)).reason())
                .isEqualTo(UnsureReason.UNREADABLE);
        assertThat(ImageAnalyser.analyse("<svg xmlns=\"http://www.w3.org/2000/svg\"><g/></svg>"
                .getBytes(StandardCharsets.UTF_8)).reason()).isEqualTo(UnsureReason.NOTHING_PAINTED);
    }

    @Test
    void cssColoursAreReadInTheirCommonForms() {
        assertThat(SvgColours.colour("#ABC")).map(HexColour::hex).contains("#AABBCC");
        assertThat(SvgColours.colour("#ff000000")).isEmpty();
        assertThat(SvgColours.colour("rgb(100%, 0%, 50%)")).map(HexColour::hex).contains("#FF0080");
        assertThat(SvgColours.colour("rgba(0,0,255,0)")).isEmpty();
        assertThat(SvgColours.colour("Grey")).map(HexColour::hex).contains("#808080");
        assertThat(SvgColours.colour("rgb(1.2.3, 0, 0)")).isEmpty();
        assertThat(SvgColours.colour("chartreuse")).isEmpty();
    }

    // ----- helpers -------------------------------------------------------------------------------------------------

    /** Three flat colours, {@code size} px across, in the middle of a 1200 px sheet of {@code ground}. */
    private static void smallLogo(Graphics2D g, int size, Color ground) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(ground);
        g.fillRect(0, 0, 1200, 1200);
        double at = (1200 - size) / 2.0;
        g.setColor(RED);
        g.fill(new Ellipse2D.Double(at, at, size, size));
        g.setColor(NAVY);
        g.fill(new Ellipse2D.Double(at + size * 0.2, at + size * 0.2, size * 0.35, size * 0.35));
        g.setColor(new Color(0x1F, 0x8A, 0x4C));
        g.fill(new Ellipse2D.Double(at + size * 0.5, at + size * 0.55, size * 0.3, size * 0.3));
    }

    private static boolean close(String hex, String wanted) {
        return HexColour.parse(hex).orElseThrow().distance(HexColour.parse(wanted).orElseThrow()) <= 12;
    }

    private static byte[] greyPng(int side, int level) {
        BufferedImage image = new BufferedImage(side, side, BufferedImage.TYPE_BYTE_GRAY);
        for (int i = 0; i < side * side; i++) {
            image.getRaster().setSample(i % side, i / side, 0, level);
        }
        return write(image, "png");
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    private static byte[] png(int w, int h, int type, Consumer<Graphics2D> draw) {
        BufferedImage image = new BufferedImage(w, h, type);
        Graphics2D g = image.createGraphics();
        try {
            draw.accept(g);
        } finally {
            g.dispose();
        }
        return write(image, "png");
    }

    private static byte[] write(BufferedImage image, String format) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, format, out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] jpeg(BufferedImage image, float quality) {
        try {
            Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
            ImageWriter writer = writers.next();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (var stream = new MemoryCacheImageOutputStream(out)) {
                writer.setOutput(stream);
                ImageWriteParam param = writer.getDefaultWriteParam();
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
                writer.write(null, new IIOImage(image, null, null), param);
            } finally {
                writer.dispose();
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A PNG signature and an IHDR chunk with a valid CRC, and nothing else. */
    private static byte[] pngHeaderOnly(int width, int height) {
        ByteBuffer ihdr = ByteBuffer.allocate(17);
        ihdr.put("IHDR".getBytes(StandardCharsets.ISO_8859_1)).putInt(width).putInt(height)
                .put((byte) 8).put((byte) 2).put((byte) 0).put((byte) 0).put((byte) 0);
        CRC32 crc = new CRC32();
        crc.update(ihdr.array());
        ByteBuffer png = ByteBuffer.allocate(8 + 4 + 17 + 4);
        png.put(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A}).putInt(13).put(ihdr.array())
                .putInt((int) crc.getValue());
        return png.array();
    }
}
