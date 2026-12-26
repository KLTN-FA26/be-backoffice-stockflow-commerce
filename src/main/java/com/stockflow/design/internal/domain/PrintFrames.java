package com.stockflow.design.internal.domain;

import com.stockflow.product.api.BoxModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.PrintOption;
import com.stockflow.product.api.ProductModel;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where a print layout lets a design print on one print area, in the area's surface coordinates (design-3d-print plan
 * §3.2 "Kiểu vùng in", §4.4; §10.1 V17, V19; §10.0 N2): the frames an element must sit in, the seam it must keep out
 * of, the safe lines it should keep inside, and the bleed it may reach into past a frame's edge. The model's printable
 * band stays the print area (decisions 2026-12-01, 12-03); a layout only draws frames inside it.
 *
 * <ul>
 *   <li>A cup on one side: one frame {@code frameWidthMm} wide, centred on the front - the middle of the unrolled band,
 *       opposite the seam the band is unrolled at.</li>
 *   <li>A cup on two sides: two frames, 180 degrees apart, at a quarter and three quarters of the band. Not front and
 *       back as the plan's table reads: the back of the cup is where the studio unrolls the band, so a frame centred
 *       there would be cut in two halves at the ends of the canvas and no element could be placed in it whole.</li>
 *   <li>A cup all round: the whole band; the seam is the strip {@code seamGapMm} wide where the band's two ends meet,
 *       half at each end of the canvas.</li>
 *   <li>A frame is {@code frameHeightMm} tall (the band's height when none is set), centred on the band. A frame wider
 *       or taller than the band has room for is cut to the band: a configuration the resolver let through is not the
 *       customer's fault.</li>
 *   <li>A bag: each face is its own frame; one side prints {@code FRONT}, two sides {@code FRONT} and {@code BACK},
 *       all round every face.</li>
 *   <li>A box: as a bag, but it is the lid that is seen first: one side prints {@code TOP}, two sides {@code TOP} and
 *       {@code FRONT}, all round the six faces (owner decision 2026-12-26).</li>
 * </ul>
 */
final class PrintFrames {

    /** The bag faces each layout prints. */
    private static final Map<String, Set<String>> BAG_FACES = Map.of(
            "ONE_SIDE", Set.of("FRONT"),
            "TWO_SIDES", Set.of("FRONT", "BACK"));
    /** The box faces each layout prints. */
    private static final Map<String, Set<String>> BOX_FACES = Map.of(
            "ONE_SIDE", Set.of("TOP"),
            "TWO_SIDES", Set.of("TOP", "FRONT"));

    /** A rectangle of surface coordinates: {@code u} across, {@code v} down. */
    record Window(double u0, double u1, double v0, double v1) {
        boolean contains(PrintSurface.Uv p, double growSides, double growEnds) {
            return p.u() >= u0 - growSides && p.u() <= u1 + growSides && p.v() >= v0 - growEnds
                    && p.v() <= v1 + growEnds;
        }
    }

    private final boolean printed;
    private final List<Window> windows;
    private final boolean framed;
    private final double seamFrom;
    private final double seamTo;
    private final String seamMode;
    private final double seamGap;
    private final double safeTop;
    private final double safeBottom;
    private final double safeSide;
    private final double bleed;
    private final boolean seamed;

    private PrintFrames(boolean printed, List<Window> windows, boolean framed, boolean seamed, double seamFrom,
                        double seamTo, String seamMode, double seamGap, PrintOption rule) {
        this.printed = printed;
        this.windows = List.copyOf(windows);
        this.framed = framed;
        this.seamed = seamed;
        this.seamFrom = seamFrom;
        this.seamTo = seamTo;
        this.seamMode = seamMode;
        this.seamGap = seamGap;
        this.safeTop = mm(rule.safeTopMm());
        this.safeBottom = mm(rule.safeBottomMm());
        this.safeSide = mm(rule.safeSideMm());
        this.bleed = mm(rule.bleedMm());
    }

    /** The frames of {@code rule}'s layout on {@code area} of a product of {@code model}. */
    static PrintFrames of(PrintOption rule, ProductModel model, PrintArea area, PrintSurface surface) {
        double u0 = surface.uFrom();
        double u1 = surface.uTo();
        double v0 = surface.vFrom();
        double v1 = surface.vTo();
        Window whole = new Window(u0, u1, v0, v1);
        if (!(model instanceof CupModel)) {
            Set<String> faces = (model instanceof BoxModel ? BOX_FACES : BAG_FACES).get(rule.printLayout());
            boolean printed = faces == null || faces.contains(area.code());
            return new PrintFrames(printed, List.of(whole), false, false, u0, u1, null, 0, rule);
        }
        double around = surface.around();
        double band = surface.band();
        double height = Math.min(rule.frameHeightMm() == null ? band : mm(rule.frameHeightMm()), band);
        double top = v0 + (band - height) / 2;
        double bottom = top + height;
        return switch (rule.printLayout()) {
            case "ONE_SIDE" -> {
                double width = Math.min(mm(rule.frameWidthMm()), around);
                double mid = u0 + around / 2;
                yield new PrintFrames(true, List.of(new Window(mid - width / 2, mid + width / 2, top, bottom)), true,
                        false, u0, u1, null, 0, rule);
            }
            case "TWO_SIDES" -> {
                double width = Math.min(mm(rule.frameWidthMm()), around / 2);
                double first = u0 + around / 4;
                double second = u0 + 3 * around / 4;
                yield new PrintFrames(true, List.of(new Window(first - width / 2, first + width / 2, top, bottom),
                        new Window(second - width / 2, second + width / 2, top, bottom)), true, false, u0, u1, null,
                        0, rule);
            }
            default -> {
                double gap = Math.min(mm(rule.seamGapMm()), around);
                yield new PrintFrames(true, List.of(new Window(u0, u1, top, bottom)), height < band,
                        rule.seamMode() != null && gap > 0, u0 + gap / 2, u1 - gap / 2, rule.seamMode(), gap, rule);
            }
        };
    }

    /** Whether the layout prints on this area at all (a bag's or a box's face it leaves out does not). */
    boolean printed() {
        return printed;
    }

    /** Whether the frames are narrower than the print area, so being on the area is not enough. */
    boolean framed() {
        return framed;
    }

    /** The frames, in surface coordinates. */
    List<Window> windows() {
        return windows;
    }

    /** The frame every point lies in, grown by the bleed past its edges (not past a seam); null when none holds all. */
    Window frameOf(List<PrintSurface.Uv> points) {
        for (Window window : windows) {
            double sides = seamed || seamMode != null ? 0 : bleed;
            if (points.stream().allMatch(p -> window.contains(p, sides, bleed))) {
                return window;
            }
        }
        return null;
    }

    /** Whether any point lies on the seam strip. */
    boolean onSeam(List<PrintSurface.Uv> points) {
        return seamed && points.stream().anyMatch(p -> p.u() < seamFrom || p.u() > seamTo);
    }

    /** The seam's mode ({@code GAP}, {@code OVERLAP}, {@code GLUE}), or null when the layout has none. */
    String seamMode() {
        return seamMode;
    }

    double seamGap() {
        return seamGap;
    }

    /** How far past the top, bottom and sides of a frame an element may reach: none past a seam. */
    double bleed() {
        return bleed;
    }

    /**
     * The safe lines {@code points} cross inside {@code frame}: {@code TOP}, {@code BOTTOM}, {@code SIDE} (on a cup all
     * round, the sides are the seam's edges).
     */
    List<String> safeLinesCrossed(Window frame, List<PrintSurface.Uv> points) {
        double minU = points.stream().mapToDouble(PrintSurface.Uv::u).min().orElse(0);
        double maxU = points.stream().mapToDouble(PrintSurface.Uv::u).max().orElse(0);
        double minV = points.stream().mapToDouble(PrintSurface.Uv::v).min().orElse(0);
        double maxV = points.stream().mapToDouble(PrintSurface.Uv::v).max().orElse(0);
        double left = seamMode != null ? seamFrom : frame.u0();
        double right = seamMode != null ? seamTo : frame.u1();
        java.util.ArrayList<String> crossed = new java.util.ArrayList<>();
        if (safeTop > 0 && minV < frame.v0() + safeTop) {
            crossed.add("TOP");
        }
        if (safeBottom > 0 && maxV > frame.v1() - safeBottom) {
            crossed.add("BOTTOM");
        }
        if (safeSide > 0 && (minU < left + safeSide || maxU > right - safeSide)) {
            crossed.add("SIDE");
        }
        return crossed;
    }

    double safeTop() {
        return safeTop;
    }

    double safeBottom() {
        return safeBottom;
    }

    double safeSide() {
        return safeSide;
    }

    private static double mm(BigDecimal value) {
        return value == null ? 0 : value.doubleValue();
    }
}
