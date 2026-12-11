package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.DocumentSamples;
import com.stockflow.common.label.LabelFonts;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;
import com.stockflow.fulfillment.internal.service.LoadingSheetDocument.Drawn;
import com.stockflow.fulfillment.internal.service.LoadingSheetPen.Ink;
import com.stockflow.fulfillment.internal.service.LoadingSheetPen.Zone;
import com.stockflow.fulfillment.internal.service.LoadingSheetScenarios.Scenario;
import com.stockflow.fulfillment.internal.service.LoadingSheetViews.Mark;
import com.stockflow.fulfillment.internal.service.LoadingSheetViews.View;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.imageio.ImageIO;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The loading sheet of a vehicle (kltn-docs 09 §4.2 step 5; the WF04 design chosen 05/12/2026), checked on every load
 * of {@link LoadingSheetScenarios} - from three cartons in a pickup to 220 over several pages, names far longer than
 * their column, cartons too small for a number.
 *
 * <p>The owner's warning on this sheet was text drawn over text. So besides what it says, each scenario is checked for
 * where it says it, twice over: in the sheet's own record of what it drew (every piece of text inside the box it was
 * laid into, no two pieces overlapping, every number on a drawing on its carton's face with nothing drawn over it, no
 * caption on a carton), and in the PDF itself, glyph by glyph as a reader extracts them, so a mistake in the record
 * cannot hide one on the page. The totals are worked out here from the data and must be what is printed.</p>
 *
 * <p>Run with {@code -Dloading-sheet.png=<folder>} to have every page written there as a PNG to look at.</p>
 */
class LoadingSheetDocumentTest {

    private static final LoadingSheetDocument DOCUMENT = new LoadingSheetDocument(new LabelFonts(),
            DocumentSamples.seller());
    private static final NumberFormat VI = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi"));
    private static final float MARGIN = 34;

    static Stream<Scenario> scenarios() {
        return LoadingSheetScenarios.all().stream();
    }

    private static Drawn drawn(Scenario s) throws IOException {
        Drawn d = DOCUMENT.draw(s.facts());
        DocumentSamples.keep("loading-sheet-" + s.name(), d.pdf());
        String folder = System.getProperty("loading-sheet.png");
        if (folder != null) {
            try (PDDocument doc = Loader.loadPDF(d.pdf())) {
                PDFRenderer renderer = new PDFRenderer(doc);
                for (int p = 0; p < doc.getNumberOfPages(); p++) {
                    ImageIO.write(renderer.renderImageWithDPI(p, 110), "png",
                            new File(folder, "after-" + s.name() + "-p" + (p + 1) + ".png"));
                }
            }
        }
        return d;
    }

    // ---- nothing overlaps ---------------------------------------------------------------------------------------

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    @DisplayName("every piece of text stays inside the box it was laid into and inside the page, and no two overlap")
    void noTextOverlaps(Scenario s) throws IOException {
        Drawn d = drawn(s);
        Map<String, List<Zone>> zones = new LinkedHashMap<>();
        for (Zone z : d.zones()) {
            zones.computeIfAbsent(z.page() + "|" + z.name(), k -> new ArrayList<>()).add(z);
        }
        for (Ink ink : d.inks()) {
            List<Zone> own = zones.getOrDefault(ink.page() + "|" + ink.zone(), List.of());
            assertThat(own.stream().anyMatch(z -> contains(z.box(), ink.box(), 0.15)))
                    .as("%s: '%s' (%s, page %d) inside its box %s", s.name(), ink.text(), ink.zone(), ink.page() + 1,
                            own.stream().map(Zone::box).toList())
                    .isTrue();
            Rectangle2D b = ink.box();
            assertThat(b.getMinX() >= MARGIN - 0.5 && b.getMaxX() <= LoadingSheetPen.PAGE_WIDTH - MARGIN + 0.5
                    && b.getMinY() >= 10 && b.getMaxY() <= LoadingSheetPen.PAGE_HEIGHT - 20)
                    .as("%s: '%s' inside the page margins: %s", s.name(), ink.text(), b).isTrue();
        }
        List<Ink> inks = d.inks();
        for (int i = 0; i < inks.size(); i++) {
            for (int j = i + 1; j < inks.size(); j++) {
                Ink a = inks.get(i);
                Ink b = inks.get(j);
                if (a.page() == b.page()) {
                    assertThat(shrunk(a.box(), 0.05).intersects(shrunk(b.box(), 0.05)))
                            .as("%s page %d: '%s' (%s) overlaps '%s' (%s)", s.name(), a.page() + 1, a.text(), a.zone(),
                                    b.text(), b.zone())
                            .isFalse();
                }
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    @DisplayName("on the drawings: a number sits inside its own carton's outline with nothing drawn over it, no "
            + "two numbers meet, and no caption lies on a carton")
    void drawingsKeepTheirWordsApart(Scenario s) throws IOException {
        Drawn d = drawn(s);
        assertThat(d.views()).isNotEmpty();
        for (View view : d.views()) {
            for (Mark mark : view.marks()) {
                assertThat(mark.face().contains(shrunk(mark.box(), 0.05)))
                        .as("%s: number %s inside its own carton's outline", s.name(), mark.text()).isTrue();
                assertThat(mark.face()).as("%s: number %s's outline is its carton's", s.name(), mark.text())
                        .isSameAs(view.outlines().get(mark.drawn()));
                for (int j = mark.drawn() + 1; j < view.outlines().size(); j++) {
                    assertThat(view.outlines().get(j).intersects(shrunk(mark.box(), 0.05)))
                            .as("%s: number %s is not under a carton drawn in front of it", s.name(), mark.text())
                            .isFalse();
                }
            }
            for (Rectangle2D caption : view.captions()) {
                for (int k : view.cartons()) {
                    assertThat(view.outlines().get(k).intersects(shrunk(caption, 0.05)))
                            .as("%s: a caption at %s lies on no carton", s.name(), caption).isFalse();
                }
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    @DisplayName("in the PDF as a reader extracts it, glyph by glyph: no two glyphs overlap and all are inside the "
            + "page margins")
    void glyphsDoNotOverlap(Scenario s) throws IOException {
        Drawn d = drawn(s);
        try (PDDocument doc = Loader.loadPDF(d.pdf())) {
            for (int page = 1; page <= doc.getNumberOfPages(); page++) {
                List<Rectangle2D> glyphs = new ArrayList<>();
                List<String> chars = new ArrayList<>();
                PDFTextStripper stripper = new PDFTextStripper() {
                    @Override
                    protected void processTextPosition(TextPosition text) {
                        if (!text.getUnicode().isBlank()) {
                            float size = text.getFontSizeInPt();
                            // The body of the glyph: baseline to x-height and a little, inside its advance.
                            glyphs.add(new Rectangle2D.Double(text.getXDirAdj() + 0.2, text.getYDirAdj() - size * 0.62,
                                    Math.max(0.1, text.getWidthDirAdj() - 0.4), size * 0.62));
                            chars.add(text.getUnicode());
                        }
                        super.processTextPosition(text);
                    }
                };
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                stripper.getText(doc);
                for (int i = 0; i < glyphs.size(); i++) {
                    Rectangle2D g = glyphs.get(i);
                    assertThat(g.getMinX() >= MARGIN - 1 && g.getMaxX() <= LoadingSheetPen.PAGE_WIDTH - MARGIN + 1)
                            .as("%s page %d: '%s' inside the margins", s.name(), page, chars.get(i)).isTrue();
                    for (int j = i + 1; j < glyphs.size(); j++) {
                        assertThat(g.intersects(glyphs.get(j)))
                                .as("%s page %d: glyph '%s' at %s overlaps '%s' at %s", s.name(), page, chars.get(i),
                                        g, chars.get(j), glyphs.get(j))
                                .isFalse();
                    }
                }
            }
        }
    }

    // ---- what it says -----------------------------------------------------------------------------------------

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    @DisplayName("the totals are the data's: cartons, pieces, weight, volume in the tiles and the table, each line's "
            + "pieces = cartons x pieces a carton, the lines add up, and every carton is listed once in loading order")
    void totalsMatchTheData(Scenario s) throws IOException {
        Drawn d = drawn(s);
        LoadingSheetDocument.Facts f = s.facts();
        List<Layout.Box> boxes = f.layout().boxes();
        long units = 0;
        BigDecimal kg = BigDecimal.ZERO;
        long mm3 = 0;
        for (Layout.Box b : boxes) {
            units += f.cartons().get(b.ref()).units();
            kg = kg.add(b.weightKg());
            mm3 += (long) b.origMm().l() * b.origMm().w() * b.origMm().h();
        }
        BigDecimal m3 = BigDecimal.valueOf(mm3).movePointLeft(9);
        NumberFormat kgf = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi"));
        kgf.setMaximumFractionDigits(2);
        NumberFormat m3f = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi"));
        m3f.setMinimumFractionDigits(3);
        m3f.setMaximumFractionDigits(3);

        assertThat(text(d, "tile.cartons")).isEqualTo(VI.format(boxes.size()));
        assertThat(text(d, "tile.units")).isEqualTo(VI.format(units));
        assertThat(text(d, "tile.weight")).startsWith(kgf.format(kg) + " / ");
        assertThat(text(d, "tile.volume")).startsWith(m3f.format(m3) + " / ");
        assertThat(text(d, "goods.total.cartons")).isEqualTo(VI.format(boxes.size()) + " thùng");
        assertThat(text(d, "goods.total.units")).isEqualTo(VI.format(units) + " cái");
        assertThat(text(d, "goods.total.kg")).isEqualTo(kgf.format(kg));
        assertThat(text(d, "goods.total.m3")).isEqualTo(m3f.format(m3));
        BigDecimal kgPct = kg.multiply(BigDecimal.valueOf(100)).divide(f.layout().maxPayloadKg(), 1,
                RoundingMode.HALF_UP);
        assertThat(text(d, "tile.weight.detail")).startsWith(VI.format(kgPct) + "%");

        long lineCartons = 0;
        long lineUnits = 0;
        List<Integer> numbers = new ArrayList<>();
        for (int i = 1; text(d, "goods.line" + i + ".cartons") != null; i++) {
            long n = number(text(d, "goods.line" + i + ".cartons"));
            long per = number(text(d, "goods.line" + i + ".perCarton"));
            long all = number(text(d, "goods.line" + i + ".units"));
            assertThat(all).as("line %d: pieces = cartons x pieces a carton", i).isEqualTo(n * per);
            lineCartons += n;
            lineUnits += all;
            Matcher m = Pattern.compile("(\\d+)(?:–(\\d+))?").matcher(text(d, "goods.line" + i + ".numbers"));
            long counted = 0;
            while (m.find()) {
                int from = Integer.parseInt(m.group(1));
                int to = m.group(2) == null ? from : Integer.parseInt(m.group(2));
                for (int k = from; k <= to; k++) {
                    numbers.add(k);
                }
                counted += to - from + 1;
            }
            assertThat(counted).as("line %d: its carton numbers are as many as its cartons", i).isEqualTo(n);
        }
        assertThat(lineCartons).isEqualTo(boxes.size());
        assertThat(lineUnits).isEqualTo(units);
        assertThat(numbers).as("every loading number in exactly one line").hasSize(boxes.size())
                .doesNotHaveDuplicates();

        String all = DocumentSamples.compact(d.pdf());
        List<Integer> at = new ArrayList<>();
        for (Layout.Box b : boxes.stream().sorted(java.util.Comparator.comparingInt(Layout.Box::loadSequence))
                .toList()) {
            String lpn = f.cartons().get(b.ref()).lpn();
            int first = all.indexOf(lpn);
            assertThat(first).as("%s listed", lpn).isNotNegative();
            assertThat(all.indexOf(lpn, first + 1)).as("%s listed once", lpn).isNegative();
            at.add(first);
        }
        assertThat(at).as("in loading order").isSorted();
    }

    @Test
    @DisplayName("the chosen design's load (two orders): head, tiles, both views and the view from above, the goods per "
            + "order with who receives it, the steps, the list and three signatures - every Vietnamese letter intact")
    void twoOrders() throws Exception {
        Drawn d = drawn(LoadingSheetScenarios.twoOrders());
        String text = DocumentSamples.text(d.pdf());
        assertThat(d.pages()).isEqualTo(2);
        assertThat(text).contains("CÔNG TY TNHH SẢN XUẤT BAO BÌ AN PHÁT", "MST 0312345678", "PHIẾU XẾP HÀNG",
                "Xe 1/1 · Box truck 2.5 t (xe tải 2,5 tấn) · Chuyến LD-20261205-0001", "Số: LD-20261205-0001",
                "Trang 1/2", "Trang 2/2", "Kế hoạch", "LP-20261205-0001", "Mã vận đơn", "AB-CH-AC", "Biển số",
                "AB-123-123", "Nguyễn Văn Quyết · 0933113112", "Kho Bình Dương", "430 × 180 × 180 cm",
                "20:40 ngày 05/12/2026", "Số thùng", "29", "2 đơn hàng", "16.000", "2 dòng hàng",
                "294,5 / 2.500 kg", "11,8% tải trọng", "1,682 / 13,93 m³", "12,1% lòng xe",
                "Nhìn từ bên trái xe", "Nhìn từ bên phải xe", "Nhìn từ trên xuống", "ĐẦU XE", "CỬA XE",
                "Đơn SO-20261030-700096", "Đơn SO-20261204-000001", "HÀNG TRÊN XE",
                "Hồ Thị Thương · 21 Chi Lăng, Phường Phú Xuân, TP. Huế", "Cộng đơn", "Tổng cộng", "29 thùng",
                "16.000 cái", "1–26", "27–29", "TRÌNH TỰ XẾP (2 BƯỚC)", "Bước 1/2", "Bước 2/2",
                "DANH SÁCH THÙNG THEO THỨ TỰ XẾP", "LPN-20261205-7009601 · C1", "Giữ nguyên", "50 × 35 × 30",
                "NGƯỜI XẾP HÀNG", "ĐIỀU PHỐI KHO", "TÀI XẾ", "(Ký, ghi rõ họ tên)");
        assertThat(text).as("no glyph replaced by a question mark").doesNotContain("?");
        assertThat(text).as("no carton is x of N (decision 05/12/2026)").doesNotContainPattern("Thùng \\d+/\\d+");
    }

    @Test
    @DisplayName("three cartons of one item keep the whole sheet on one page, coloured by item")
    void smallLoadOnOnePage() throws Exception {
        Drawn d = drawn(LoadingSheetScenarios.oneSku());
        assertThat(d.pages()).isEqualTo(1);
        assertThat(DocumentSamples.text(d.pdf())).contains("Màu theo mặt hàng.", "LYGIAY12-T1201-0318912343-07",
                "DANH SÁCH THÙNG THEO THỨ TỰ XẾP", "Trang 1/1", "TÀI XẾ").doesNotContain("TRÌNH TỰ XẾP");
    }

    @Test
    @DisplayName("long names, addresses and codes are printed whole, wrapped inside their boxes - never cut")
    void longTextIsWrappedNotCut() throws Exception {
        Drawn d = drawn(LoadingSheetScenarios.longText());
        String compact = DocumentSamples.compact(d.pdf());
        assertThat(compact).contains("LYGIAY16-T1201-0318912343-07-IN-LOGO-HAI-MAU-NAP-CAU-KRAFT-XUAT-KHAU",
                "CÔNGTYTRÁCHNHIỆMHỮUHẠNTHƯƠNGMẠIDỊCHVỤSẢNXUẤTBAOBÌGIẤYVÀNHỰAMIỀNNAMVIỆTNAM",
                "TânĐôngHiệp,ThànhphốHồChíMinh", "51C-246.80/51R-999.99(rơmoóc)",
                "NguyễnTrầnHoàngPhươngBảoNgọcThiênLong", "WB-20261205-ABCDEFGH-123456789",
                "Xe1/3·Xetảithùngkín5tấncóbửngnânghạthủylực(thuêngoài,hợpđồngkhung2026)")
                .doesNotContain("...", "…");
    }

    @Test
    @DisplayName("cartons too small for a number: drawn without one, and the sheet says the list has them all")
    void tinyCartons() throws Exception {
        Drawn d = drawn(LoadingSheetScenarios.tiny());
        assertThat(d.views().stream().mapToInt(View::unnumbered).sum()).isPositive();
        assertThat(DocumentSamples.text(d.pdf())).contains("Hình 3D chỉ ghi số ở thùng trên cùng của mỗi chồng.",
                "số của mọi thùng có ở danh sách thùng");
    }

    @Test
    @DisplayName("a turned carton says Xoay and is listed with its placed sizes")
    void turnedCartons() throws Exception {
        String text = DocumentSamples.text(drawn(LoadingSheetScenarios.turned()).pdf());
        assertThat(text).contains("Xoay", "Giữ nguyên", "35 × 50 × 30");
    }

    @Test
    @DisplayName("a long carton list runs over pages: the page count on every page, the list's header repeated")
    void manyPages() throws Exception {
        Drawn d = drawn(LoadingSheetScenarios.manyPages());
        assertThat(d.pages()).isGreaterThanOrEqualTo(4);
        for (int page = 1; page <= d.pages(); page++) {
            String onPage = DocumentSamples.text(d.pdf(), page);
            assertThat(onPage).contains("Trang %d/%d".formatted(page, d.pages()));
            if (page > 2 && onPage.contains("LPN-")) {
                assertThat(onPage).contains("Mã thùng (LPN) · nhãn");
            }
        }
    }

    @Test
    @DisplayName("not booked yet: dashes and 'Chưa có chuyến', the vehicle type falls back to its code, nothing invented")
    void beforeBooking() throws Exception {
        LoadingSheetDocument.Facts f = LoadingSheetScenarios.oneSku().facts();
        LoadingSheetDocument.Facts unbooked = new LoadingSheetDocument.Facts(f.planCode(), null, null, 1, null, null,
                null, null, null, f.layout(), f.cartons(), Map.of(), f.printedAt());
        String text = DocumentSamples.text(DOCUMENT.render(unbooked));
        assertThat(text).contains("Mã chuyến Chưa có chuyến", "Biển số —", "Tài xế —", "Kho xuất —",
                "Xe 1/1 · TRUCK", "Số: LP-20261205-0002 #1");
        assertThat(text).as("no waybill number: no blank row for it (XR-2)").doesNotContain("Mã vận đơn");
    }

    @Test
    @DisplayName("XR-2, BR-24: a trip assigned prints its trip code under 'Mã chuyến' and no 'Mã vận đơn' row; a trip of "
            + "before keeps its waybill number")
    void tripCodeNotWaybill() throws Exception {
        LoadingSheetDocument.Facts f = LoadingSheetScenarios.oneSku().facts();
        LoadingSheetDocument.Facts assigned = new LoadingSheetDocument.Facts(f.planCode(), "SFC-HCM-261211-001-4",
                f.vehicleType(), 1, f.warehouse(), null, "51C-123.45", "Tài", "0912000001", f.layout(), f.cartons(),
                f.orders(), f.printedAt());
        String text = DocumentSamples.text(DOCUMENT.render(assigned));
        assertThat(text).contains("Mã chuyến SFC-HCM-261211-001-4", "Biển số 51C-123.45").doesNotContain("Mã vận đơn");
        assertThat(text(DOCUMENT.draw(assigned), "facts.load")).isEqualTo("SFC-HCM-261211-001-4");

        LoadingSheetDocument.Facts ofBefore = new LoadingSheetDocument.Facts(f.planCode(), "LD-20261204-0001",
                f.vehicleType(), 1, f.warehouse(), "WB-1", "51C-123.45", "Tài", null, f.layout(), f.cartons(),
                f.orders(), f.printedAt());
        assertThat(text(DOCUMENT.draw(ofBefore), "facts.waybill")).isEqualTo("WB-1");
    }

    @Test
    @DisplayName("a carton whose contents are not on record prints no piece count, and the totals say unknown")
    void unknownPieces() throws Exception {
        LoadingSheetDocument.Facts f = LoadingSheetScenarios.oneSku().facts();
        Map<String, LoadingSheetDocument.Carton> cartons = new LinkedHashMap<>();
        f.cartons().forEach((ref, c) -> cartons.put(ref, new LoadingSheetDocument.Carton(c.lpn(), c.label(),
                c.order(), c.shipment(), c.product(), null)));
        Drawn d = DOCUMENT.draw(new LoadingSheetDocument.Facts(f.planCode(), f.loadCode(), f.vehicleType(), 1,
                f.warehouse(), f.waybill(), f.plate(), f.driver(), f.driverPhone(), f.layout(), cartons, f.orders(),
                f.printedAt()));
        assertThat(text(d, "tile.units")).isEqualTo("—");
        assertThat(text(d, "goods.total.units")).isEqualTo("—");
    }

    @Test
    @DisplayName("a vehicle with no carton still prints and says it is empty")
    void emptyVehicle() throws Exception {
        LoadingSheetDocument.Facts f = LoadingSheetScenarios.oneSku().facts();
        Layout empty = new Layout(2, "TRUCK-5T", UUID.randomUUID(), new Layout.Dims(5200, 2050, 2050),
                new BigDecimal("5000"), List.of(), List.of(), 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        byte[] pdf = DOCUMENT.render(new LoadingSheetDocument.Facts(f.planCode(), f.loadCode(), null, 2, null, null,
                null, null, null, empty, Map.of(), Map.of(), f.printedAt()));
        assertThat(DocumentSamples.pages(pdf)).isEqualTo(1);
        assertThat(DocumentSamples.text(pdf)).contains("Xe này chưa có thùng nào.", "0 thùng");
    }

    @Test
    @DisplayName("a name with a tab or an emoji still prints: nothing throws, the emoji becomes '?'")
    void awkwardText() throws Exception {
        LoadingSheetDocument.Facts f = LoadingSheetScenarios.oneSku().facts();
        byte[] pdf = DOCUMENT.render(new LoadingSheetDocument.Facts(f.planCode(), f.loadCode(), "Xe\t5 tấn 🚚", 1,
                f.warehouse(), f.waybill(), f.plate(), "Tài xế 😀", null, f.layout(), f.cartons(), f.orders(),
                f.printedAt()));
        assertThat(DocumentSamples.text(pdf)).contains("Xe 5 tấn ?", "Tài xế ?");
    }

    @Test
    @DisplayName("the drawings are coloured by order: both orders' colours are on page one, the reserved corners grey")
    void coloursByOrder() throws Exception {
        Drawn d = drawn(LoadingSheetScenarios.fourOrders());
        try (PDDocument doc = Loader.loadPDF(d.pdf())) {
            BufferedImage page = new PDFRenderer(doc).renderImageWithDPI(0, 100);
            assertThat(count(page, 0xA9D6F5)).as("first order's colour").isPositive();
            assertThat(count(page, 0xF5C6A0)).as("second order's colour").isPositive();
            assertThat(count(page, 0xB0B5BD)).as("the reserved corners' grey").isPositive();
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    /** The text drawn in a zone (its pieces joined), or null when nothing was drawn there. */
    private static String text(Drawn d, String zone) {
        StringBuilder out = new StringBuilder();
        Ink last = null;
        for (Ink ink : d.inks()) {
            if (ink.zone().equals(zone)) {
                if (last != null) {
                    boolean sameLine = Math.abs(last.box().getMinY() - ink.box().getMinY()) < 0.5;
                    boolean touching = sameLine && Math.abs(last.box().getMaxX() - ink.box().getMinX()) < 0.5;
                    out.append(touching ? "" : " ");
                }
                out.append(ink.text());
                last = ink;
            }
        }
        return last == null ? null : out.toString();
    }

    private static long number(String text) {
        return Long.parseLong(text.replace(".", "").trim());
    }

    private static boolean contains(Rectangle2D outer, Rectangle2D inner, double slack) {
        return inner.getMinX() >= outer.getMinX() - slack && inner.getMaxX() <= outer.getMaxX() + slack
                && inner.getMinY() >= outer.getMinY() - slack && inner.getMaxY() <= outer.getMaxY() + slack;
    }

    private static Rectangle2D shrunk(Rectangle2D r, double by) {
        return new Rectangle2D.Double(r.getX() + by, r.getY() + by, Math.max(0, r.getWidth() - 2 * by),
                Math.max(0, r.getHeight() - 2 * by));
    }

    private static int count(BufferedImage image, int rgb) {
        int found = 0;
        for (int x = 0; x < image.getWidth(); x++) {
            for (int y = 0; y < image.getHeight(); y++) {
                if ((image.getRGB(x, y) & 0xFFFFFF) == rgb) {
                    found++;
                }
            }
        }
        return found;
    }
}
