package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.DocumentFormats;
import com.stockflow.common.document.DocumentParts;
import com.stockflow.common.document.Letterhead;
import com.stockflow.common.document.SellerLetterhead;
import com.stockflow.common.label.LabelFonts;
import com.stockflow.fulfillment.internal.domain.loadplanning.Layout;
import com.stockflow.fulfillment.internal.service.LoadingSheetPen.Align;
import com.stockflow.fulfillment.internal.service.LoadingSheetPen.Ink;
import com.stockflow.fulfillment.internal.service.LoadingSheetPen.Line;
import com.stockflow.fulfillment.internal.service.LoadingSheetPen.Run;
import com.stockflow.fulfillment.internal.service.LoadingSheetPen.Zone;
import com.stockflow.fulfillment.internal.service.LoadingSheetViews.Kind;
import com.stockflow.fulfillment.internal.service.LoadingSheetViews.Sizes;
import com.stockflow.fulfillment.internal.service.LoadingSheetViews.Solid;
import com.stockflow.fulfillment.internal.service.LoadingSheetViews.View;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.Set;

/**
 * The loading sheet of one vehicle of a load plan as a PDF (kltn-docs 09 §4.2 step 5, §3 Output): what the loaders read
 * at the dock and the driver takes along, in the design the owner chose on 05/12/2026 (WF04 document set, item 1).
 *
 * <p>Page one is the vehicle at a glance: the plan, the trip, the booking, four tiles (cartons, pieces, weight against
 * the payload, volume against the inside, each with a bar), the load drawn from the door at the left and the right
 * side and from above ({@link LoadingSheetViews}), coloured by order when the vehicle carries several and by item when
 * it carries one, and the table "Hàng trên xe": per order, one row per kind of carton - SKU and name, how many
 * cartons, pieces a carton, pieces in all, size, weight, volume, and the loading numbers of those cartons ("Thùng số"),
 * which are the numbers on the drawings. Then, on a page of its own when the load goes on in more than one step: the
 * steps drawn one by one, the cartons one per line in loading order with a box to tick, and the three signatures. A
 * small load keeps it all on one page.</p>
 *
 * <p>Why not the kit every other paper uses ({@link com.stockflow.common.document.BusinessDocument}): this is a
 * drawing read at a dock, not a paper two companies sign; it is set in the label fonts as the other papers worked
 * from at a counter are ({@link com.stockflow.common.label.FormDocument}), and its table has rows the kit's has not (an
 * order's heading across all columns, a colour key in a cell). Every word is laid into a box it was measured for
 * ({@link LoadingSheetPen}): long names, addresses and codes wrap inside their column or tile, never cut and never
 * over the next.</p>
 *
 * <p>No carton is "x of N" (decision 05/12/2026): "Thùng số" is the loading order only. Weight is gross, as weighed;
 * nothing unknown is invented - a carton whose contents are not on record prints no piece count, and the totals over it
 * say they are unknown rather than short.</p>
 */
@Component
class LoadingSheetDocument {

    /**
     * Everything the sheet says besides the layout. A text not known (no trip yet, not booked) is null.
     *
     * @param vehicleCount how many vehicles the plan has: "Xe 1/2"
     * @param cartons      what each carton of the layout is, by the layout box's {@code ref}
     * @param orders       who receives each order, by order number
     */
    record Facts(String planCode, String loadCode, String vehicleType, int vehicleCount, String warehouse,
                 String waybill, String plate, String driver, String driverPhone, Layout layout,
                 Map<String, Carton> cartons, Map<String, Order> orders, Instant printedAt) {
    }

    /**
     * One carton: its LPN and label code, the order and shipment it goes with, the item's name and the pieces in it
     * (null when not on record).
     */
    record Carton(String lpn, String label, String order, String shipment, String product, Integer units) {
    }

    /** Who receives an order and where; either may be null. */
    record Order(String orderNumber, String recipient, String address) {
    }

    /** The PDF and what was drawn on it, for the tests that check nothing overlaps. */
    record Drawn(byte[] pdf, List<Ink> inks, List<Zone> zones, List<View> views, int pages) {
    }

    private static final Locale VI = Locale.forLanguageTag("vi");
    private static final Color GREEN = new Color(0x1F6F50);
    private static final Color GREY = new Color(0x4B5563);
    private static final Color MUTED = LoadingSheetPen.MUTED;
    private static final Color RULE = new Color(0xD1D5DB);
    private static final Color FAINT = new Color(0xE5E7EB);
    private static final Color TRACK = new Color(0xF3F4F6);
    private static final Color BAR_OK = new Color(0x2F7D5B);
    private static final Color BAR_HIGH = new Color(0xC9892B);
    private static final Color HEAD_FILL = new Color(0xEEF5F1);
    private static final Color HEAD_LINE = new Color(0xCFD8D3);
    private static final Color BODY_LINE = new Color(0xE1E5E3);
    private static final Color GROUP_FILL = new Color(0xF8FAF9);
    /** Soft fills dark text stays readable on, given to the orders (or the items) in loading order. */
    private static final Color[] PALETTE = {new Color(0xA9D6F5), new Color(0xF5C6A0), new Color(0xB8E0B1),
            new Color(0xF2B8C6), new Color(0xD6C4F0), new Color(0xF2E29A), new Color(0x9FDCD3), new Color(0xE8B4F0),
            new Color(0xC9D68A), new Color(0xF0B3A3), new Color(0xA6B8F0), new Color(0xD9CBB0)};

    private static final float MARGIN = 34;
    private static final float LEFT = MARGIN;
    private static final float WIDTH = LoadingSheetPen.PAGE_WIDTH - 2 * MARGIN;
    private static final float TOP = LoadingSheetPen.PAGE_HEIGHT - 31;
    /** Content stops here; the foot is under it. */
    private static final float BOTTOM = 36;
    /** The view from above is at most this tall: a narrow vehicle's would otherwise push the goods off page one. */
    private static final float TOP_VIEW = 84;

    /** Room to sign by hand under each title, about 13 mm: three people sign at a dock, no one seals. */
    private static final float SIGNING = 36;

    private final LabelFonts fonts;
    private final SellerLetterhead letterhead;

    LoadingSheetDocument(LabelFonts fonts, SellerLetterhead letterhead) {
        this.fonts = fonts;
        this.letterhead = letterhead;
    }

    byte[] render(Facts facts) {
        return draw(facts).pdf();
    }

    Drawn draw(Facts facts) {
        try (LoadingSheetPen pen = new LoadingSheetPen(fonts)) {
            Sheet sheet = new Sheet(pen, DocumentParts.bundle(), letterhead.get(), facts);
            sheet.compose();
            String title = sheet.t("title") + " " + facts.planCode() + " #" + facts.layout().seq();
            byte[] pdf = pen.save(title);
            return new Drawn(pdf, pen.inks(), pen.zones(), sheet.views.views(), pen.pageCount());
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not draw the loading sheet of " + facts.planCode(), ex);
        }
    }

    // ---- what the sheet says, worked out once ---------------------------------------------------------------------

    /** A kind of carton of one order: same SKU, pieces, size. */
    private record CartonKind(String order, String sku, String product, Integer units, Layout.Dims size,
                         List<Layout.Box> boxes) {

        BigDecimal kg() {
            return boxes.stream().map(Layout.Box::weightKg).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        BigDecimal m3() {
            return BigDecimal.valueOf((long) size.l() * size.w() * size.h() * boxes.size()).movePointLeft(9);
        }

        Long pieces() {
            return units == null ? null : (long) units * boxes.size();
        }
    }

    /** A run of cartons loaded one after another of the same order and SKU: one step. */
    private record Step(String order, String sku, List<Layout.Box> boxes) {
    }

    // ---- the drawing ------------------------------------------------------------------------------------------------

    private final class Sheet {

        private final LoadingSheetPen pen;
        private final ResourceBundle t;
        private final Letterhead head;
        private final Facts f;
        private final LoadingSheetViews views;
        private final NumberFormat number = NumberFormat.getNumberInstance(VI);
        private final NumberFormat kgFormat = NumberFormat.getNumberInstance(VI);
        private final NumberFormat m3Format = NumberFormat.getNumberInstance(VI);
        private final NumberFormat m3Short = NumberFormat.getNumberInstance(VI);
        private final List<Layout.Box> boxes;
        private final Map<String, List<Layout.Box>> byOrder = new LinkedHashMap<>();
        private final List<CartonKind> lines = new ArrayList<>();
        private final List<Step> steps = new ArrayList<>();
        private final boolean colourByOrder;
        private final Map<String, Color> colours = new LinkedHashMap<>();
        private float headHeight;
        private float y;

        Sheet(LoadingSheetPen pen, ResourceBundle t, Letterhead head, Facts f) {
            this.pen = pen;
            this.t = t;
            this.head = head;
            this.f = f;
            this.views = new LoadingSheetViews(pen, new LoadingSheetViews.Captions(t("draw.cab"), t("draw.door"),
                    t("draw.doorShort"), t("draw.leftWall"), t("draw.rightWall"), t("draw.layers")));
            number.setMaximumFractionDigits(1);
            kgFormat.setMaximumFractionDigits(2);
            m3Format.setMinimumFractionDigits(3);
            m3Format.setMaximumFractionDigits(3);
            m3Short.setMinimumFractionDigits(2);
            m3Short.setMaximumFractionDigits(2);
            boxes = f.layout().boxes().stream().sorted(Comparator.comparingInt(Layout.Box::loadSequence)).toList();
            Map<String, CartonKind> byKind = new LinkedHashMap<>();
            for (Layout.Box box : boxes) {
                Carton c = carton(box);
                String order = c.order() == null ? "" : c.order();
                byOrder.computeIfAbsent(order, k -> new ArrayList<>()).add(box);
                String key = order + "|" + box.partName() + "|" + c.units() + "|" + box.origMm();
                byKind.computeIfAbsent(key, k -> new CartonKind(order, box.partName(), c.product(), c.units(),
                        box.origMm(), new ArrayList<>())).boxes().add(box);
                Step last = steps.isEmpty() ? null : steps.getLast();
                if (last != null && last.order().equals(order) && last.sku().equals(box.partName())) {
                    last.boxes().add(box);
                } else {
                    List<Layout.Box> run = new ArrayList<>();
                    run.add(box);
                    steps.add(new Step(order, box.partName(), run));
                }
            }
            for (String order : byOrder.keySet()) {
                byKind.values().stream().filter(l -> l.order().equals(order)).forEach(lines::add);
            }
            colourByOrder = byOrder.size() > 1;
            for (Layout.Box box : boxes) {
                colours.putIfAbsent(colourKey(box), PALETTE[colours.size() % PALETTE.length]);
            }
        }

        String t(String key) {
            return t.getString("loading-sheet.pdf." + key);
        }

        private Carton carton(Layout.Box box) {
            Carton c = f.cartons().get(box.ref());
            return c != null ? c : new Carton(null, box.label(), null, null, null, null);
        }

        private String colourKey(Layout.Box box) {
            return colourByOrder ? Objects.toString(carton(box).order(), "") : box.partName();
        }

        private Color colour(Layout.Box box) {
            return colours.get(colourKey(box));
        }

        private String or(String value) {
            return value == null || value.isBlank() ? t("unknown") : value;
        }

        private String kg(BigDecimal value) {
            return kgFormat.format(value);
        }

        private String cm(int mm) {
            return number.format(mm / 10.0);
        }

        private String dims(int l, int w, int h) {
            return cm(l) + " × " + cm(w) + " × " + cm(h);
        }

        // ---- the parts ---------------------------------------------------------------------------------------------

        void compose() throws IOException {
            headHeight = measureHead();
            page();
            title();
            facts();
            tiles();
            isoViews();
            topAndLegend();
            goods();
            boolean manySteps = steps.size() > 1;
            if (manySteps) {
                page();
                steps();
            }
            if (!boxes.isEmpty()) {
                float need = 9.5f * 1.3f + 8 + listHeight() + signaturesHeight();
                if (!manySteps && y - need < BOTTOM) {
                    page();
                }
                list();
            }
            signatures();
            finish();
        }

        private void page() throws IOException {
            pen.newPage();
            drawHead();
            y = TOP - headHeight - 10;
        }

        /** Starts a new page unless {@code height} still fits on this one. */
        private void room(float height) throws IOException {
            if (y - height < BOTTOM) {
                page();
            }
        }

        // ---- head and foot ------------------------------------------------------------------------------------------

        private float docBoxWidth() throws IOException {
            String code = docCode();
            float no = pen.width(false, 8, t("docNo") + " ") + pen.width(true, 10, code);
            float page = pen.width(false, 8, t("page").formatted(99, 99));
            return Math.max(no, page) + 14;
        }

        private String docCode() {
            return f.loadCode() != null ? f.loadCode() : f.planCode() + " #" + f.layout().seq();
        }

        private List<Run> companyLine() {
            List<String> parts = new ArrayList<>();
            if (head.address() != null) {
                parts.add(head.address());
            }
            if (head.taxCode() != null) {
                parts.add("MST " + head.taxCode());
            }
            return List.of(new Run(String.join(" · ", parts), false, GREY));
        }

        private float headLeftWidth() throws IOException {
            return WIDTH - docBoxWidth() - 12;
        }

        private float measureHead() throws IOException {
            float w = headLeftWidth();
            int name = pen.wrap(List.of(new Run(head.name(), true, GREEN)), 11, w).size();
            int address = pen.wrap(companyLine(), 7.5f, w).size();
            float left = LoadingSheetPen.height(name, 11) + 2 + LoadingSheetPen.height(address, 7.5f);
            return Math.max(left, docBoxHeight()) + 4;
        }

        private float docBoxHeight() {
            return LoadingSheetPen.height(1, 10) + LoadingSheetPen.height(1, 8) + 2 + 10;
        }

        private void drawHead() throws IOException {
            float w = headLeftWidth();
            float top = TOP;
            float used = pen.paragraph(List.of(new Run(head.name(), true, GREEN)), 11, LEFT, top, w, Align.LEFT,
                    "head.company");
            pen.paragraph(companyLine(), 7.5f, LEFT, top - used - 2, w, Align.LEFT, "head.address");
            float bw = docBoxWidth();
            float bx = LEFT + WIDTH - bw;
            float bh = docBoxHeight();
            pen.roundRect(bx, top - bh, bw, bh, 3, null, RULE, 0.6f);
            float inner = bw - 14;
            float codeTop = top - 5;
            pen.zone("head.no", new Rectangle2D.Float(bx + 7, codeTop - LoadingSheetPen.height(1, 10), inner,
                    LoadingSheetPen.height(1, 10)));
            float noWidth = pen.width(false, 8, t("docNo") + " ");
            float codeWidth = pen.width(true, 10, docCode());
            float start = bx + 7 + inner - noWidth - codeWidth;
            float baseline = codeTop - LoadingSheetPen.ASCENT * 10;
            pen.text(false, 8, start, baseline, t("docNo"), GREY, "head.no");
            pen.text(true, 10, start + noWidth, baseline, docCode(), GREEN, "head.no");
            pen.line(LEFT, top - headHeight, LEFT + WIDTH, top - headHeight, GREEN, 1.6f);
        }

        /** The page numbers in the head's box and the foot of every page, once the count is known. */
        private void finish() throws IOException {
            int count = pen.pageCount();
            String foot = f.planCode() + " · " + t("footerVehicle").formatted(f.layout().seq())
                    + (f.loadCode() == null ? "" : " · " + f.loadCode());
            for (int i = 0; i < count; i++) {
                pen.reopen(i);
                float bw = docBoxWidth();
                float bx = LEFT + WIDTH - bw;
                String page = t("page").formatted(i + 1, count);
                float pageTop = TOP - 5 - LoadingSheetPen.height(1, 10) - 2;
                Rectangle2D zone = new Rectangle2D.Float(bx + 7, pageTop - LoadingSheetPen.height(1, 8), bw - 14,
                        LoadingSheetPen.height(1, 8));
                pen.zone("head.page", zone);
                pen.text(false, 8, bx + bw - 7 - pen.width(false, 8, page),
                        pageTop - LoadingSheetPen.ASCENT * 8, page, GREY, "head.page");
                pen.line(LEFT, 27, LEFT + WIDTH, 27, FAINT, 0.6f);
                float pw = pen.width(false, 7, page);
                pen.zone("foot.page", new Rectangle2D.Float(LEFT + WIDTH - pw, 17 - 7 * LoadingSheetPen.DESCENT,
                        pw, LoadingSheetPen.height(1, 7)));
                pen.text(false, 7, LEFT + WIDTH - pw, 17, page, MUTED, "foot.page");
                float room = WIDTH - pw - 12;
                float size = pen.fit(false, foot, 7, 5, room);
                pen.zone("foot.left", new Rectangle2D.Float(LEFT, 17 - 7 * LoadingSheetPen.DESCENT, room,
                        LoadingSheetPen.height(1, 7)));
                List<Line> footLines = pen.wrap(List.of(new Run(foot, false, MUTED)), size, room);
                pen.lines(footLines.subList(0, 1), size, LEFT, 17 + LoadingSheetPen.ASCENT * size, room, Align.LEFT,
                        "foot.left");
            }
        }

        // ---- page one -------------------------------------------------------------------------------------------

        private void title() throws IOException {
            y -= pen.paragraph(List.of(new Run(t("title"), true, GREEN)), 16, LEFT, y, WIDTH, Align.CENTRE,
                    "title") + 3;
            String type = f.vehicleType() == null || f.vehicleType().isBlank() ? f.layout().code() : f.vehicleType();
            List<Run> sub = new ArrayList<>(List.of(Run.of(t("vehicleOf").formatted(f.layout().seq(),
                    Math.max(f.vehicleCount(), f.layout().seq())) + " · " + type)));
            if (f.loadCode() != null) {
                sub.add(Run.of(" · " + t("trip") + " "));
                sub.add(Run.bold(f.loadCode()));
            }
            y -= pen.paragraph(sub, 9, LEFT, y, WIDTH, Align.CENTRE, "subtitle") + 7;
        }

        private void facts() throws IOException {
            String driver = f.driver() == null || f.driver().isBlank() ? null
                    : f.driverPhone() == null || f.driverPhone().isBlank() ? f.driver()
                    : f.driver() + " · " + f.driverPhone();
            Layout.Dims inner = f.layout().innerMm();
            // XR-2, BR-24: the trip code is the "load" row; the waybill number row is a trip of before's only, so a trip
            // assigned prints no blank "Mã vận đơn".
            String[] innerRow = {"inner", t("inner").formatted(cm(inner.l()), cm(inner.w()), cm(inner.h()))};
            String[] loadRow = {"load", f.loadCode() == null ? t("noLoad") : f.loadCode()};
            String[][] left = f.waybill() == null || f.waybill().isBlank()
                    ? new String[][] {{"plan", f.planCode()}, loadRow, innerRow}
                    : new String[][] {{"plan", f.planCode()}, loadRow, {"waybill", f.waybill()}, innerRow};
            String[][] right = {{"plate", or(f.plate())}, {"driver", or(driver)}, {"warehouse", or(f.warehouse())},
                    {"printedOn", DocumentFormats.moment(f.printedAt())}};
            float size = 8.6f;
            float column = (WIDTH - 16) / 2;
            float label = 96;
            for (int i = 0; i < Math.max(left.length, right.length); i++) {
                float h = 0;
                for (int side = 0; side < 2; side++) {
                    String[][] column0 = side == 0 ? left : right;
                    if (i >= column0.length) {
                        continue;
                    }
                    String[] pair = column0[i];
                    float x = LEFT + side * (column + 16);
                    pen.paragraph(List.of(Run.muted(t("label." + pair[0]))), size, x, y, label - 6, Align.LEFT,
                            "facts." + pair[0] + ".label");
                    h = Math.max(h, pen.paragraph(List.of(Run.bold(or(pair[1]))), size, x + label, y,
                            column - label, Align.LEFT, "facts." + pair[0]));
                }
                y -= h + 2.2f;
            }
            y -= 4;
        }

        private void tiles() throws IOException {
            BigDecimal kg = boxes.stream().map(Layout.Box::weightKg).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal m3 = volume(boxes);
            Layout.Dims inner = f.layout().innerMm();
            BigDecimal innerM3 = BigDecimal.valueOf((long) inner.l() * inner.w() * inner.h()).movePointLeft(9);
            BigDecimal payload = f.layout().maxPayloadKg();
            BigDecimal kgPct = percent(kg, payload);
            BigDecimal m3Pct = percent(m3, innerM3);
            Long units = pieces(boxes);
            String[][] tiles = {
                    {"cartons", t("tile.cartons"), number.format(boxes.size()),
                            t("tile.orders").formatted(byOrder.size())},
                    {"units", t("tile.units"), units == null ? t("unknown") : number.format(units),
                            t("tile.lines").formatted(lines.size())},
                    {"weight", t("tile.weight"), t("tile.weightValue").formatted(kg(kg), kg(payload)),
                            t("tile.payload").formatted(number.format(kgPct))},
                    {"volume", t("tile.volume"), t("tile.volumeValue").formatted(m3Format.format(m3),
                            m3Short.format(innerM3)), t("tile.space").formatted(number.format(m3Pct))}};
            BigDecimal[] bars = {null, null, kgPct, m3Pct};
            float[] share = {0.8f, 0.8f, 1.2f, 1.2f};
            float gap = 6;
            float unit = (WIDTH - 3 * gap) / 4f;
            float pad = 6;
            // Measure first: every tile is as tall as the tallest.
            float[] widths = new float[4];
            float[] valueSize = new float[4];
            float tallest = 0;
            for (int i = 0; i < 4; i++) {
                widths[i] = unit * share[i];
                float inside = widths[i] - 2 * pad;
                valueSize[i] = pen.fit(true, tiles[i][2], 11, 7, inside);
                float h = LoadingSheetPen.height(pen.wrap(List.of(Run.muted(tiles[i][1])), 7.4f, inside).size(), 7.4f)
                        + 2 + LoadingSheetPen.height(pen.wrap(List.of(Run.bold(tiles[i][2])), valueSize[i], inside)
                        .size(), valueSize[i])
                        + (bars[i] == null ? 0 : 8)
                        + 2 + LoadingSheetPen.height(pen.wrap(List.of(Run.muted(tiles[i][3])), 7.2f, inside).size(),
                        7.2f);
                tallest = Math.max(tallest, h);
            }
            float height = tallest + 2 * 4.5f;
            float x = LEFT;
            for (int i = 0; i < 4; i++) {
                float inside = widths[i] - 2 * pad;
                pen.roundRect(x, y - height, widths[i], height, 3, null, RULE, 0.6f);
                float at = y - 4.5f;
                at -= pen.paragraph(List.of(Run.muted(tiles[i][1])), 7.4f, x + pad, at, inside, Align.LEFT,
                        "tile." + tiles[i][0] + ".label") + 2;
                at -= pen.paragraph(List.of(Run.bold(tiles[i][2])), valueSize[i], x + pad, at, inside, Align.LEFT,
                        "tile." + tiles[i][0]);
                if (bars[i] != null) {
                    double fraction = Math.max(0, Math.min(1, bars[i].doubleValue() / 100));
                    pen.roundRect(x + pad, at - 6, inside, 4.5f, 2.2f, TRACK, null, 0);
                    if (fraction > 0) {
                        pen.roundRect(x + pad, at - 6, (float) Math.max(4.5, inside * fraction), 4.5f, 2.2f,
                                bars[i].doubleValue() > 100 ? BAR_HIGH : BAR_OK, null, 0);
                    }
                    at -= 8;
                }
                pen.paragraph(List.of(Run.muted(tiles[i][3])), 7.2f, x + pad, at - 2, inside, Align.LEFT,
                        "tile." + tiles[i][0] + ".detail");
                x += widths[i] + gap;
            }
            y -= height + 7;
        }

        private void isoViews() throws IOException {
            float column = (WIDTH - 9) / 2;
            float figure = 148;
            float captionH = 0;
            List<List<Line>> captions = new ArrayList<>();
            for (String side : new String[] {"left", "right"}) {
                List<Line> c = pen.wrap(List.of(Run.bold(t("view." + side)), Run.of(" · " + t("view." + side + "Hint"))),
                        8, column);
                captions.add(c);
                captionH = Math.max(captionH, LoadingSheetPen.height(c.size(), 8));
            }
            room(captionH + 3 + figure);
            List<Solid> solids = solids(boxes, null);
            for (int side = 0; side < 2; side++) {
                float x = LEFT + side * (column + 9);
                String zone = "view." + (side == 0 ? "left" : "right");
                pen.zone(zone + ".caption", new Rectangle2D.Float(x, y - captionH, column, captionH));
                pen.lines(captions.get(side), 8, x, y, column, Align.LEFT, zone + ".caption");
                float top = y - captionH - 3;
                pen.roundRect(x, top - figure, column, figure, 3, null, FAINT, 0.6f);
                Rectangle2D area = new Rectangle2D.Float(x + 2, top - figure + 2, column - 4, figure - 4);
                pen.zone(zone, area);
                views.iso(area, f.layout().innerMm(), solids, side == 0, new Sizes(6.5f, 6), zone);
            }
            y -= captionH + 3 + figure + 8;
        }

        private List<Solid> solids(List<Layout.Box> shown, Set<Integer> current) {
            List<Solid> out = new ArrayList<>();
            for (Layout.Block g : f.layout().gussets()) {
                out.add(Solid.of(g));
            }
            for (Layout.Box box : shown) {
                boolean ghost = current != null && !current.contains(box.loadSequence());
                out.add(Solid.of(box, ghost ? LoadingSheetViews.GHOST_GREY : colour(box),
                        ghost ? Kind.GHOST : Kind.CARTON));
            }
            return out;
        }

        private void topAndLegend() throws IOException {
            float leftW = WIDTH * 0.5f;
            float rightX = LEFT + leftW + 14;
            float rightW = WIDTH - leftW - 14;
            List<Line> caption = pen.wrap(List.of(Run.bold(t("view.top")), Run.of(" · " + t("view.topHint"))), 8,
                    leftW);
            float captionH = LoadingSheetPen.height(caption.size(), 8);
            float drawing = views.topHeight(f.layout().innerMm(), leftW, TOP_VIEW, 6.5f);
            room(Math.max(captionH + 3 + drawing, 60));
            pen.zone("top.caption", new Rectangle2D.Float(LEFT, y - captionH, leftW, captionH));
            pen.lines(caption, 8, LEFT, y, leftW, Align.LEFT, "top.caption");
            Rectangle2D area = new Rectangle2D.Float(LEFT, y - captionH - 3 - drawing, leftW, drawing);
            pen.zone("top", area);
            List<Solid> solids = solids(boxes, null);
            views.top(area, f.layout().innerMm(), solids, TOP_VIEW, 6.5f, "top");
            float left = captionH + 3 + drawing;

            boolean unnumbered = views.views().stream().anyMatch(v -> v.unnumbered() > 0);
            float at = y;
            at -= pen.paragraph(List.of(Run.bold(t("howto.numbers")), Run.of(" " + t("howto.numbersHint") + " "),
                    Run.bold(t("howto.frontToDoor")), Run.of(t("howto.rest"))), 8, rightX, at, rightW, Align.LEFT,
                    "howto") + 5;
            at -= legend(rightX, at, rightW) + 4;
            String note = (colourByOrder ? t("note.byOrder") : t("note.bySku")) + " " + t("note.scale") + " "
                    + t("note.topOnly") + (unnumbered ? " " + t("note.unnumbered") : "");
            at -= pen.paragraph(List.of(Run.muted(note)), 7.6f, rightX, at, rightW, Align.LEFT, "note");
            y -= Math.max(left, y - at) + 10;
        }

        /** One key per colour, flowing in rows: a chip and its order (or item). Returns the height used. */
        private float legend(float x, float top, float width) throws IOException {
            List<String> texts = new ArrayList<>();
            List<Color> chips = new ArrayList<>();
            colours.forEach((key, colour) -> {
                texts.add(colourByOrder ? t("legend.order").formatted(key) : key);
                chips.add(colour);
            });
            if (!f.layout().gussets().isEmpty()) {
                texts.add(t("legend.gusset"));
                chips.add(LoadingSheetViews.GUSSET_GREY);
            }
            float size = 7.8f;
            float chip = 7.5f;
            float lineH = LoadingSheetPen.height(1, size);
            float at = x;
            float row = top;
            float rowHeight = 0;
            for (int i = 0; i < texts.size(); i++) {
                float textRoom = width - chip - 4;
                List<Line> wrapped = pen.wrap(List.of(Run.of(texts.get(i))), size, textRoom);
                float textW = wrapped.stream().map(Line::width).max(Float::compare).orElse(0f);
                float need = chip + 4 + textW;
                if (at > x && at + need > x + width) {
                    row -= rowHeight + 3;
                    at = x;
                    rowHeight = 0;
                }
                float h = LoadingSheetPen.height(wrapped.size(), size);
                pen.roundRect(at, row - lineH / 2 - chip / 2 - 0.5f, chip, chip, 1.2f, chips.get(i), GREY, 0.5f);
                String zone = "legend." + i;
                pen.zone(zone, new Rectangle2D.Float(at + chip + 4, row - h, textW, h));
                pen.lines(wrapped, size, at + chip + 4, row, textW, Align.LEFT, zone);
                at += need + 10;
                rowHeight = Math.max(rowHeight, h);
            }
            return top - row + rowHeight;
        }

        // ---- the goods table ------------------------------------------------------------------------------------

        private void goods() throws IOException {
            List<Col> cols = List.of(new Col("chip", "", 0, Align.LEFT), new Col("sku", t("goods.col.sku"), 3,
                            Align.LEFT), new Col("cartons", t("goods.col.cartons"), 0, Align.RIGHT),
                    new Col("perCarton", t("goods.col.perCarton"), 0, Align.RIGHT),
                    new Col("units", t("goods.col.units"), 0, Align.RIGHT),
                    new Col("size", t("goods.col.size"), 0, Align.RIGHT),
                    new Col("kg", t("goods.col.weight"), 0, Align.RIGHT),
                    new Col("m3", t("goods.col.volume"), 0, Align.RIGHT),
                    new Col("numbers", t("goods.col.numbers"), 0, Align.RIGHT));
            List<Row> rows = new ArrayList<>();
            int lineNo = 0;
            for (Map.Entry<String, List<Layout.Box>> order : byOrder.entrySet()) {
                rows.add(Row.span("order." + order.getKey(), orderHeading(order.getKey(), order.getValue())));
                for (CartonKind l : lines) {
                    if (!l.order().equals(order.getKey())) {
                        continue;
                    }
                    lineNo++;
                    List<Integer> seqs = l.boxes().stream().map(Layout.Box::loadSequence).toList();
                    rows.add(new Row("line" + lineNo, List.of(Cell.chip(colours.get(colourByOrder ? l.order()
                                    : l.sku())),
                            new Cell(l.product() == null || l.product().isBlank() ? List.of(List.of(Run.bold(l.sku())))
                                    : List.of(List.of(Run.bold(l.sku())), List.of(Run.muted(l.product())))),
                            Cell.of(number.format(l.boxes().size())),
                            Cell.of(l.units() == null ? t("unknown") : number.format(l.units())),
                            Cell.of(l.pieces() == null ? t("unknown") : number.format(l.pieces())),
                            Cell.of(dims(l.size().l(), l.size().w(), l.size().h())),
                            Cell.of(kg(l.kg())), Cell.of(m3Format.format(l.m3())), Cell.of(ranges(seqs))),
                            null, false));
                }
                if (byOrder.size() > 1) {
                    Long pieces = pieces(order.getValue());
                    rows.add(new Row("orderTotal." + order.getKey(), List.of(Cell.of(""),
                            Cell.of(t("goods.orderTotal")), Cell.of(number.format(order.getValue().size())),
                            Cell.of(""), Cell.of(pieces == null ? t("unknown") : number.format(pieces)), Cell.of(""),
                            Cell.of(kg(weight(order.getValue()))), Cell.of(m3Format.format(volume(order.getValue()))),
                            Cell.of("")), null, true));
                }
            }
            if (boxes.isEmpty()) {
                rows.add(Row.span("empty", List.of(Run.of(t("empty")))));
            }
            Long pieces = pieces(boxes);
            rows.add(new Row("total", List.of(Cell.of(""), Cell.of(t("goods.total")),
                    Cell.of(t("goods.cartons").formatted(number.format(boxes.size()))), Cell.of(""),
                    Cell.of(pieces == null ? t("unknown") : t("goods.units").formatted(number.format(pieces))),
                    Cell.of(""), Cell.of(kg(weight(boxes))), Cell.of(m3Format.format(volume(boxes))), Cell.of("")),
                    HEAD_FILL, true));
            fitColumns(cols, rows, 7.8f);
            heading(t("goods.heading"), cols, rows, 7.8f);
            table("goods", cols, rows, 7.8f, 0);
            y -= 8;
        }

        private List<Run> orderHeading(String order, List<Layout.Box> of) {
            List<Run> runs = new ArrayList<>();
            runs.add(Run.of(t("goods.order") + " "));
            runs.add(Run.bold(order.isEmpty() ? t("unknown") : order));
            Set<String> shipments = new LinkedHashSet<>();
            of.forEach(b -> {
                String s = carton(b).shipment();
                if (s != null) {
                    shipments.add(s);
                }
            });
            if (!shipments.isEmpty()) {
                runs.add(Run.of(" · " + t("goods.lot").formatted(String.join(", ", shipments))));
            }
            Order o = f.orders().get(order);
            if (o != null && o.recipient() != null && !o.recipient().isBlank()) {
                runs.add(Run.of(" · " + o.recipient()));
            }
            if (o != null && o.address() != null && !o.address().isBlank()) {
                runs.add(Run.of(" · " + o.address()));
            }
            return runs;
        }

        /** "1–26" or "1–5, 9, 12–14": the loading numbers of a kind of carton, which the drawings show. */
        private String ranges(List<Integer> seqs) {
            List<Integer> sorted = seqs.stream().sorted().toList();
            List<String> parts = new ArrayList<>();
            int i = 0;
            while (i < sorted.size()) {
                int j = i;
                while (j + 1 < sorted.size() && sorted.get(j + 1) == sorted.get(j) + 1) {
                    j++;
                }
                parts.add(i == j ? String.valueOf(sorted.get(i)) : sorted.get(i) + "–" + sorted.get(j));
                i = j + 1;
            }
            return String.join(", ", parts);
        }

        // ---- the steps --------------------------------------------------------------------------------------------

        private void steps() throws IOException {
            int columns = steps.size() <= 6 ? 2 : 3;
            float gap = 9;
            float column = (WIDTH - (columns - 1) * gap) / columns;
            float figure = columns == 2 ? 110 : 92;
            Sizes sizes = columns == 2 ? new Sizes(5.5f, 5.2f) : new Sizes(5, 4.8f);
            float headH = LoadingSheetPen.height(1, 9.5f);
            boolean headed = false;
            for (int start = 0; start < steps.size(); start += columns) {
                List<List<Line>> captions = new ArrayList<>();
                float captionH = 0;
                for (int k = start; k < Math.min(steps.size(), start + columns); k++) {
                    List<Line> c = pen.wrap(stepCaption(k), 7.6f, column);
                    captions.add(c);
                    captionH = Math.max(captionH, LoadingSheetPen.height(c.size(), 7.6f));
                }
                float rowH = captionH + 3 + figure;
                room(rowH + (headed ? 0 : headH + 6));
                if (!headed) {
                    y -= pen.paragraph(List.of(Run.bold(t("steps.heading").formatted(steps.size()))), 9.5f, LEFT, y,
                            WIDTH, Align.LEFT, "steps.heading") + 6;
                    headed = true;
                }
                for (int k = start; k < Math.min(steps.size(), start + columns); k++) {
                    Step step = steps.get(k);
                    float x = LEFT + (k - start) * (column + gap);
                    String zone = "step" + (k + 1);
                    pen.zone(zone + ".caption", new Rectangle2D.Float(x, y - captionH, column, captionH));
                    pen.lines(captions.get(k - start), 7.6f, x, y, column, Align.LEFT, zone + ".caption");
                    float top = y - captionH - 3;
                    pen.roundRect(x, top - figure, column, figure, 3, null, FAINT, 0.6f);
                    Rectangle2D area = new Rectangle2D.Float(x + 2, top - figure + 2, column - 4, figure - 4);
                    pen.zone(zone, area);
                    int last = step.boxes().getLast().loadSequence();
                    Set<Integer> current = new LinkedHashSet<>();
                    step.boxes().forEach(b -> current.add(b.loadSequence()));
                    List<Layout.Box> upTo = boxes.stream().filter(b -> b.loadSequence() <= last).toList();
                    views.iso(area, f.layout().innerMm(), solids(upTo, current), true, sizes, zone);
                }
                y -= rowH + 8;
            }
            float noteH = LoadingSheetPen.height(pen.wrap(List.of(Run.muted(t("steps.note"))), 7.8f, WIDTH).size(),
                    7.8f);
            room(noteH);
            y -= pen.paragraph(List.of(Run.muted(t("steps.note"))), 7.8f, LEFT, y, WIDTH, Align.LEFT, "steps.note")
                    + 10;
        }

        private List<Run> stepCaption(int k) {
            Step step = steps.get(k);
            int first = step.boxes().getFirst().loadSequence();
            int last = step.boxes().getLast().loadSequence();
            List<Run> runs = new ArrayList<>();
            runs.add(Run.bold(t("steps.step").formatted(k + 1, steps.size())));
            runs.add(Run.of(" · " + t("steps.numbers").formatted(first == last ? String.valueOf(first)
                    : first + "–" + last) + " · " + t("steps.count").formatted(step.boxes().size()) + " "));
            runs.add(Run.bold(step.sku()));
            if (colourByOrder && !step.order().isEmpty()) {
                runs.add(Run.of(" · " + t("steps.order").formatted(step.order())));
            }
            return runs;
        }

        // ---- the carton list --------------------------------------------------------------------------------------

        private List<Col> listColumns() {
            boolean orders = byOrder.size() > 1;
            List<Col> cols = new ArrayList<>();
            cols.add(new Col("seq", t("list.col.seq"), 0, Align.LEFT));
            cols.add(new Col("lpn", t("list.col.lpn"), 1, Align.LEFT));
            if (orders) {
                cols.add(new Col("order", t("list.col.order"), 1, Align.LEFT));
            }
            cols.add(new Col("sku", t("list.col.sku"), 1, Align.LEFT));
            cols.add(new Col("placed", t("list.col.placed"), 0, Align.RIGHT));
            cols.add(new Col("orientation", t("list.col.orientation"), 0, Align.LEFT));
            cols.add(new Col("position", t("list.col.position"), 0, Align.RIGHT));
            cols.add(new Col("kg", t("list.col.weight"), 0, Align.RIGHT));
            cols.add(new Col("tick", t("list.col.loaded"), 0, Align.LEFT));
            return cols;
        }

        private List<Row> listRows() {
            boolean orders = byOrder.size() > 1;
            List<Row> rows = new ArrayList<>();
            for (Layout.Box box : boxes) {
                Carton c = carton(box);
                String label = c.label() == null ? box.label() : c.label();
                if (label != null && c.order() != null && label.startsWith(c.order() + "-")) {
                    label = label.substring(c.order().length() + 1);
                }
                List<Run> code = new ArrayList<>();
                if (c.lpn() != null && !c.lpn().isBlank()) {
                    code.add(Run.bold(c.lpn()));
                    if (label != null && !label.isBlank()) {
                        code.add(Run.muted(" · " + label));
                    }
                } else {
                    code.add(Run.bold(or(label)));
                }
                List<Cell> cells = new ArrayList<>();
                cells.add(new Cell(List.of(List.of(Run.bold(String.valueOf(box.loadSequence()))))));
                cells.add(new Cell(List.of(code)));
                if (orders) {
                    cells.add(Cell.of(or(c.order())));
                }
                cells.add(Cell.of(box.partName()));
                cells.add(Cell.of(dims(box.dMm(), box.wMm(), box.hMm())));
                cells.add(Cell.of("LWH".equals(box.orientation()) ? t("orientation.asIs") : t("orientation.turned")));
                cells.add(Cell.of(cm(box.zMm()) + " · " + cm(box.xMm()) + " · " + cm(box.yMm())));
                cells.add(Cell.of(kg(box.weightKg())));
                cells.add(Cell.tick());
                rows.add(new Row("c" + box.loadSequence(), cells, null, false));
            }
            return rows;
        }

        private float listHeight() throws IOException {
            List<Col> cols = listColumns();
            fitColumns(cols, listRows(), 7.4f);
            float h = headerHeight(cols, 7.4f);
            for (Row row : listRows()) {
                h += rowHeight(cols, row, 7.4f);
            }
            return h;
        }

        private void list() throws IOException {
            List<Col> cols = listColumns();
            List<Row> rows = listRows();
            fitColumns(cols, rows, 7.4f);
            heading(t("list.heading"), cols, rows, 7.4f);
            table("list", cols, rows, 7.4f, signaturesHeight());
        }

        // ---- signatures -------------------------------------------------------------------------------------------

        private float signaturesHeight() {
            return 12 + LoadingSheetPen.height(1, 9) + 2 + LoadingSheetPen.height(1, 7.8f) + SIGNING;
        }

        private void signatures() throws IOException {
            room(signaturesHeight());
            y -= 12;
            String[] who = {t("sign.loader"), t("sign.dispatcher"), t("sign.driver")};
            float column = WIDTH / 3;
            float used = 0;
            for (int i = 0; i < 3; i++) {
                float x = LEFT + i * column;
                float h = pen.paragraph(List.of(Run.bold(who[i])), 9, x, y, column, Align.CENTRE, "sign." + i);
                h += 2 + pen.paragraph(List.of(Run.muted(t("sign.caption"))), 7.8f, x, y - h - 2, column,
                        Align.CENTRE, "sign." + i + ".caption");
                used = Math.max(used, h);
            }
            y -= used + SIGNING;
        }

        // ---- tables -----------------------------------------------------------------------------------------------

        /** A section heading, kept on the page with the table's header and first row. */
        private void heading(String text, List<Col> cols, List<Row> rows, float size) throws IOException {
            float need = LoadingSheetPen.height(1, 9.5f) + 6 + headerHeight(cols, size)
                    + (rows.isEmpty() ? 0 : rowHeight(cols, rows.getFirst(), size));
            room(need);
            y -= pen.paragraph(List.of(Run.bold(text)), 9.5f, LEFT, y, WIDTH, Align.LEFT, "heading." + text) + 6;
        }

        private static final float PAD_X = 3.2f;
        private static final float PAD_Y = 2.2f;
        /** The rows that go over with the signatures when they do not fit under the table. */
        private static final int KEPT_WITH_END = 3;

        private final Map<List<Col>, float[]> fitted = new LinkedHashMap<>();

        private float[] widths(List<Col> cols) {
            return fitted.get(cols);
        }

        /**
         * Column widths from what the columns hold: a column of figures or short words ({@code weight} 0) is as wide as
         * its widest cell unwrapped and its heading on two lines, so a size, a position or "Giữ nguyên" stays on one
         * line; the columns of names and codes share what is left by their weights, at most what they need, and wrap
         * when that is not enough. Only when even the figures do not fit are they narrowed, and wrap too.
         */
        private void fitColumns(List<Col> cols, List<Row> rows, float size) throws IOException {
            int n = cols.size();
            float[] natural = new float[n];
            for (int i = 0; i < n; i++) {
                // A heading may take two lines, never break a word.
                String head = cols.get(i).head();
                natural[i] = pen.width(true, size, head) / 2;
                for (String word : head.split("\\s+")) {
                    natural[i] = Math.max(natural[i], pen.width(true, size, word));
                }
                while (pen.wrap(List.of(Run.bold(head)), size, natural[i]).size() > 2) {
                    natural[i] += 1;
                }
            }
            for (Row row : rows) {
                if (row.span() != null) {
                    continue;
                }
                for (int i = 0; i < n; i++) {
                    Cell cell = row.cells().get(i);
                    if (cell.chip() != null || cell.checkbox()) {
                        natural[i] = Math.max(natural[i], 8.5f);
                        continue;
                    }
                    for (List<Run> p : cell.paragraphs()) {
                        float w = 0;
                        for (Run r : emphasised(p, row.bold())) {
                            w += pen.width(r.bold(), size, r.text());
                        }
                        natural[i] = Math.max(natural[i], w);
                    }
                }
            }
            float fixed = 0;
            float flexNeed = 0;
            float weights = 0;
            for (int i = 0; i < n; i++) {
                natural[i] += 2 * PAD_X + 0.5f;
                if (cols.get(i).width() == 0) {
                    fixed += natural[i];
                } else {
                    flexNeed += natural[i];
                    weights += cols.get(i).width();
                }
            }
            float minFlex = 0;
            for (Col c : cols) {
                minFlex += c.width() > 0 ? MIN_FLEX : 0;
            }
            float[] w = new float[n];
            float fixedScale = fixed > WIDTH - minFlex ? (WIDTH - minFlex) / fixed : 1;
            float room = WIDTH - fixed * fixedScale;
            List<Integer> flex = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (cols.get(i).width() == 0) {
                    w[i] = natural[i] * fixedScale;
                } else {
                    flex.add(i);
                }
            }
            if (room >= flexNeed) {
                for (int i : flex) {
                    w[i] = natural[i] + (room - flexNeed) * cols.get(i).width() / weights;
                }
            } else {
                // Not enough for every name whole: the shorter ones (an order number, an LPN) get all they need
                // first, so only the longest wraps.
                flex.sort(Comparator.comparingDouble(i -> natural[i]));
                float left = room;
                for (int k = 0; k < flex.size(); k++) {
                    int i = flex.get(k);
                    w[i] = Math.max(MIN_FLEX, Math.min(natural[i], left / (flex.size() - k)));
                    left -= w[i];
                }
            }
            // Rounding and the floor on narrow names: whatever is over or under goes to the widest name column.
            float sum = 0;
            int widest = 0;
            for (int i = 0; i < n; i++) {
                sum += w[i];
                if (cols.get(i).width() > 0 && w[i] > w[widest]) {
                    widest = i;
                }
            }
            w[widest] += WIDTH - sum;
            fitted.put(cols, w);
        }

        /** A column of names or codes is never narrower than this: below it a word is broken letter by letter. */
        private static final float MIN_FLEX = 48;

        private float headerHeight(List<Col> cols, float size) throws IOException {
            float[] w = widths(cols);
            int most = 1;
            for (int i = 0; i < cols.size(); i++) {
                most = Math.max(most, pen.wrap(List.of(Run.bold(cols.get(i).head())), size, w[i] - 2 * PAD_X)
                        .size());
            }
            return LoadingSheetPen.height(most, size) + 2 * PAD_Y + 1;
        }

        private float rowHeight(List<Col> cols, Row row, float size) throws IOException {
            float[] w = widths(cols);
            if (row.span() != null) {
                return LoadingSheetPen.height(pen.wrap(row.span(), size, WIDTH - 2 * PAD_X).size(), size) + 2 * PAD_Y;
            }
            float most = LoadingSheetPen.height(1, size);
            for (int i = 0; i < cols.size(); i++) {
                most = Math.max(most, cellHeight(row.cells().get(i), size, w[i] - 2 * PAD_X, row.bold()));
            }
            return most + 2 * PAD_Y;
        }

        private float cellHeight(Cell cell, float size, float width, boolean bold) throws IOException {
            if (cell.chip() != null || cell.checkbox()) {
                return 8;
            }
            float h = 0;
            int n = 0;
            for (List<Run> p : cell.paragraphs()) {
                n += pen.wrap(emphasised(p, bold), size, width).size();
            }
            h += LoadingSheetPen.height(n, size);
            return h;
        }

        private List<Run> emphasised(List<Run> runs, boolean bold) {
            return bold ? runs.stream().map(r -> new Run(r.text(), true, r.colour())).toList() : runs;
        }

        private void drawHeader(String name, List<Col> cols, float size) throws IOException {
            float[] w = widths(cols);
            float h = headerHeight(cols, size);
            pen.fill(LEFT, y - h, WIDTH, h, HEAD_FILL);
            float x = LEFT;
            for (int i = 0; i < cols.size(); i++) {
                pen.frame(x, y - h, w[i], h, HEAD_LINE, 0.5f);
                Col c = cols.get(i);
                pen.paragraph(List.of(Run.bold(c.head())), size, x + PAD_X, y - PAD_Y, w[i] - 2 * PAD_X, c.align(),
                        name + ".head." + c.key());
                x += w[i];
            }
            y -= h;
        }

        /**
         * The table, its header repeated on every page it runs onto. {@code after} is what must follow it on the same
         * page (the signatures): its last rows go over with it rather than leave it alone on a page.
         */
        private void table(String name, List<Col> cols, List<Row> rows, float size, float after) throws IOException {
            float[] w = widths(cols);
            drawHeader(name, cols, size);
            float[] heights = new float[rows.size()];
            for (int i = 0; i < rows.size(); i++) {
                heights[i] = rowHeight(cols, rows.get(i), size);
            }
            int tail = Math.max(0, rows.size() - KEPT_WITH_END);
            float tailHeight = 0;
            for (int i = tail; i < rows.size(); i++) {
                tailHeight += heights[i];
            }
            for (int i = 0; i < rows.size(); i++) {
                Row row = rows.get(i);
                float h = heights[i];
                boolean keepTail = after > 0 && i == tail && i > 0 && y - tailHeight - after < BOTTOM;
                if (y - h < BOTTOM || keepTail) {
                    page();
                    drawHeader(name, cols, size);
                }
                if (row.fill() != null || row.span() != null) {
                    pen.fill(LEFT, y - h, WIDTH, h, row.fill() != null ? row.fill() : GROUP_FILL);
                }
                if (row.span() != null) {
                    pen.frame(LEFT, y - h, WIDTH, h, BODY_LINE, 0.5f);
                    pen.paragraph(row.span(), size, LEFT + PAD_X, y - PAD_Y, WIDTH - 2 * PAD_X, Align.LEFT,
                            name + "." + row.key());
                    y -= h;
                    continue;
                }
                float x = LEFT;
                for (int c = 0; c < cols.size(); c++) {
                    pen.frame(x, y - h, w[c], h, BODY_LINE, 0.5f);
                    Cell cell = row.cells().get(c);
                    String zone = name + "." + row.key() + "." + cols.get(c).key();
                    float inner = w[c] - 2 * PAD_X;
                    if (cell.chip() != null) {
                        pen.roundRect(x + PAD_X, y - PAD_Y - 8, 8, 8, 1.5f, cell.chip(), GREY, 0.5f);
                    } else if (cell.checkbox()) {
                        pen.roundRect(x + (w[c] - 8.5f) / 2, y - PAD_Y - 8.5f, 8.5f, 8.5f, 1.2f, null, Color.BLACK,
                                0.6f);
                    } else {
                        float at = y - PAD_Y;
                        List<Line> all = new ArrayList<>();
                        for (List<Run> p : cell.paragraphs()) {
                            all.addAll(pen.wrap(emphasised(p, row.bold()), size, inner));
                        }
                        float used = LoadingSheetPen.height(all.size(), size);
                        pen.zone(zone, new Rectangle2D.Float(x + PAD_X, at - used, inner, used));
                        pen.lines(all, size, x + PAD_X, at, inner, cols.get(c).align(), zone);
                    }
                    x += w[c];
                }
                y -= h;
            }
        }

        // ---- sums ---------------------------------------------------------------------------------------------------

        private BigDecimal weight(List<Layout.Box> of) {
            return of.stream().map(Layout.Box::weightKg).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        private BigDecimal volume(List<Layout.Box> of) {
            long mm3 = 0;
            for (Layout.Box b : of) {
                mm3 += (long) b.origMm().l() * b.origMm().w() * b.origMm().h();
            }
            return BigDecimal.valueOf(mm3).movePointLeft(9);
        }

        /** The pieces in these cartons, or null when one of them has no contents on record. */
        private Long pieces(List<Layout.Box> of) {
            long sum = 0;
            for (Layout.Box b : of) {
                Integer units = carton(b).units();
                if (units == null) {
                    return null;
                }
                sum += units;
            }
            return sum;
        }
    }

    /** {@code used} over {@code capacity}, in percent to one decimal; 0 when there is no capacity. */
    static BigDecimal percent(BigDecimal used, BigDecimal capacity) {
        if (capacity == null || capacity.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return used.multiply(BigDecimal.valueOf(100)).divide(capacity, 1, RoundingMode.HALF_UP);
    }

    private record Col(String key, String head, float width, Align align) {
    }

    /** A cell: paragraphs of runs, or a colour key, or a box to tick. */
    private record Cell(List<List<Run>> paragraphs, Color chip, boolean checkbox) {

        Cell(List<List<Run>> paragraphs) {
            this(paragraphs, null, false);
        }

        static Cell of(String text) {
            return new Cell(List.of(List.of(Run.of(text))));
        }

        static Cell chip(Color colour) {
            return new Cell(List.of(), colour, false);
        }

        static Cell tick() {
            return new Cell(List.of(), null, true);
        }
    }

    /** A row of cells, or ({@code span}) one text across the whole table. */
    private record Row(String key, List<Cell> cells, Color fill, boolean bold, List<Run> span) {

        Row(String key, List<Cell> cells, Color fill, boolean bold) {
            this(key, cells, fill, bold, null);
        }

        static Row span(String key, List<Run> runs) {
            return new Row(key, List.of(), null, false, runs);
        }
    }
}
