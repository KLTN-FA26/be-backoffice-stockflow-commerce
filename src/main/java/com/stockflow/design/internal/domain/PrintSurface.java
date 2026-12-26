package com.stockflow.design.internal.domain;

import com.stockflow.product.api.BagModel;
import com.stockflow.product.api.BoxModel;
import com.stockflow.product.api.CupModel;
import com.stockflow.product.api.PrintArea;
import com.stockflow.product.api.ProductModel;

/**
 * One print area unrolled flat, as the storefront's studio unrolls it ({@code surfaces/*.ts}): the same geometry the
 * customer laid the design out on, so the server's preflight sees an element where the customer saw it. Flat
 * coordinates are millimetres from the top-left of the area's bounding box; {@code u} runs across the print area and
 * {@code v} down from its top.
 *
 * <p>The area is the model's printable band and nothing more. The frames, seam, safe lines and bleed of a print
 * method's layout are drawn inside and around it in its surface coordinates ({@code PrintFrames}, design-3d-print plan
 * §3.2, §10.0 N2), which is why a flat point maps back to them ({@link #toSurface}).</p>
 */
public sealed interface PrintSurface permits PrintSurface.Rect, PrintSurface.Sector {

    /** A point on the flat surface, in millimetres. */
    record Point(double x, double y) {
    }

    /** A flat point and the direction that reads as "up" on the product there, in radians. */
    record Placed(double x, double y, double uprightRad) {
    }

    /** An axis-aligned box on the flat surface, in millimetres from the area's top-left. */
    record Box(double x, double y, double width, double height) {
    }

    /** The area's flat bounding box: the page the studio renders the print area on. */
    double flatWidth();

    double flatHeight();

    /** Whether this is a cone's annular sector rather than a rectangle. */
    boolean sector();

    double uFrom();

    double uTo();

    double vFrom();

    double vTo();

    /**
     * How far round the area its surface coordinates run: a cone's median circumference over the wall (the arc at the
     * wall's mid radius), a rectangle's width. The one width of the band that a print layout's frames
     * ({@code PrintFrames}) and a rectangular artwork ({@code PrintArtwork}, {@code RECT_MEDIAN}) are both measured on.
     */
    default double around() {
        return uTo() - uFrom();
    }

    /** The band's height in surface coordinates: down the slant of a cone's wall, a rectangle's height. */
    default double band() {
        return vTo() - vFrom();
    }

    /** Surface coordinates to the flat point. */
    Placed toFlat(double u, double v);

    /** Surface coordinates, {@code u} across and {@code v} down, in millimetres. */
    record Uv(double u, double v) {
    }

    /**
     * The flat point back in surface coordinates: the inverse of {@link #toFlat}. A print frame, a seam and a safe line
     * are bands of {@code u} and {@code v}, so this is how an element's outline is measured against them.
     */
    Uv toSurface(Point p);

    /** Whether {@code p} lies on the print area. */
    boolean contains(Point p);

    /**
     * Points just inside the area's outline, around all of it: an element whose outline encloses every one covers the
     * whole area - a background, cut to the area where it reaches past it.
     */
    java.util.List<Point> areaSamples();

    /** How far inside the area's outline its samples lie, so a boundary hit is never a coin flip. */
    double SAMPLE_INSET_MM = 0.01;

    /**
     * The surface of {@code area} of a product of {@code model}: a cup's wall (a sector, or a rectangle when the wall is
     * all but straight), or a face of a bag or a box.
     */
    static PrintSurface of(ProductModel model, PrintArea area) {
        return of(model, area, PrintArtwork.FLAT_DEVELOPED);
    }

    /**
     * The surface of {@code area} laid out in a print method's artwork form ({@code taperedCupArtwork}, owner decision
     * N1): a tapered cup's wall is its sector, or under {@link PrintArtwork#RECT_MEDIAN} a rectangle over the very same
     * {@code u} and {@code v} - the wall's median circumference by the band - which the printer bends to the cone, as
     * the studio draws it. A straight cup, a bag face and a box face are rectangles whatever the form; null is the
     * developed form.
     */
    static PrintSurface of(ProductModel model, PrintArea area, String taperedCupArtwork) {
        return switch (model) {
            case CupModel cup -> cup(cup, taperedCupArtwork);
            case BagModel bag -> new Rect(area.widthMm(), area.heightMm(), 0);
            case BoxModel box -> new Rect(area.widthMm(), area.heightMm(), 0);
        };
    }

    /** Below this top/bottom radius difference the wall is unrolled as a cylinder (the studio's spec §4.3). */
    double CYLINDER_TAPER_MM = 0.5;

    private static PrintSurface cup(CupModel cup, String taperedCupArtwork) {
        if ((cup.topDiameterMm() - cup.bottomDiameterMm()) / 2 < CYLINDER_TAPER_MM) {
            double slant = Math.hypot(cup.heightMm(), (cup.topDiameterMm() - cup.bottomDiameterMm()) / 2);
            return new Rect(Math.PI * cup.topDiameterMm(), slant - cup.bandTopOffsetMm() - cup.bandBottomOffsetMm(),
                    cup.bandTopOffsetMm());
        }
        Sector sector = Sector.of(cup);
        if (PrintArtwork.RECT_MEDIAN.equals(taperedCupArtwork)) {
            // The sector's own u and v, drawn straight: u from 0 to the arc at the mid radius, v the band below the rim.
            return new Rect(sector.uTo(), sector.band(), sector.vFrom());
        }
        return sector;
    }

    /**
     * A rectangle: a bag's or a box's face, or a cylindrical cup's wall.
     *
     * @param widthMm   area width
     * @param heightMm  area height
     * @param vOffsetMm {@code v} at the area's top edge (a cup's band starts below the rim)
     */
    record Rect(double widthMm, double heightMm, double vOffsetMm) implements PrintSurface {

        @Override
        public boolean sector() {
            return false;
        }

        @Override
        public double uFrom() {
            return 0;
        }

        @Override
        public double uTo() {
            return widthMm;
        }

        @Override
        public double vFrom() {
            return vOffsetMm;
        }

        @Override
        public double vTo() {
            return vOffsetMm + heightMm;
        }

        @Override
        public Placed toFlat(double u, double v) {
            return new Placed(u, v - vOffsetMm, 0);
        }

        @Override
        public Uv toSurface(Point p) {
            return new Uv(p.x(), p.y() + vOffsetMm);
        }

        @Override
        public double flatWidth() {
            return widthMm;
        }

        @Override
        public double flatHeight() {
            return heightMm;
        }

        @Override
        public boolean contains(Point p) {
            return p.x() >= 0 && p.x() <= widthMm && p.y() >= 0 && p.y() <= heightMm;
        }

        @Override
        public java.util.List<Point> areaSamples() {
            double left = SAMPLE_INSET_MM;
            double top = SAMPLE_INSET_MM;
            double right = widthMm - SAMPLE_INSET_MM;
            double bottom = heightMm - SAMPLE_INSET_MM;
            java.util.List<Point> points = new java.util.ArrayList<>();
            for (int i = 0; i <= 10; i++) {
                double fx = left + (right - left) * i / 10;
                double fy = top + (bottom - top) * i / 10;
                points.add(new Point(fx, top));
                points.add(new Point(fx, bottom));
                points.add(new Point(left, fy));
                points.add(new Point(right, fy));
            }
            return points;
        }
    }

    /**
     * A cone's wall unrolled into an annular sector about the cone's apex, closing exactly once round the cup; radii
     * from the apex, angles from straight up.
     */
    final class Sector implements PrintSurface {

        /** Angles sampled along the arcs when measuring the flat bounding box. */
        private static final int BOUNDS_SAMPLES = 256;

        private final double outerRadiusMm;
        private final double midRadiusMm;
        private final double half;
        private final double sweepRad;
        private final double trimOuterMm;
        private final double trimInnerMm;
        private final double cx;
        private final double cy;
        private final double flatWidth;
        private final double flatHeight;

        private Sector(double outerRadiusMm, double innerRadiusMm, double sweepRad, double trimOuterMm,
                       double trimInnerMm) {
            this.outerRadiusMm = outerRadiusMm;
            this.midRadiusMm = (outerRadiusMm + innerRadiusMm) / 2;
            this.sweepRad = sweepRad;
            this.half = sweepRad / 2;
            this.trimOuterMm = trimOuterMm;
            this.trimInnerMm = trimInnerMm;
            // The apex placed so the area's bounding box starts at the flat origin.
            double[] box = bounds();
            this.cx = -box[0];
            this.cy = -box[1];
            this.flatWidth = box[2] - box[0];
            this.flatHeight = box[3] - box[1];
        }

        /** The studio's {@code cupSector}: the unrolled cone of a cup. */
        static Sector of(CupModel cup) {
            double rt = cup.topDiameterMm() / 2;
            double rb = cup.bottomDiameterMm() / 2;
            double slant = Math.hypot(cup.heightMm(), rt - rb);
            double outer = rt * slant / (rt - rb);
            double inner = outer - slant;
            return new Sector(outer, inner, 2 * Math.PI * rt / outer, outer - cup.bandTopOffsetMm(),
                    inner + cup.bandBottomOffsetMm());
        }

        /**
         * Min x, min y, max x, max y about the apex of the band, sampled along its arcs - plus the axis directions inside
         * its angles, which sampling can step over.
         */
        private double[] bounds() {
            double minX = Double.POSITIVE_INFINITY;
            double minY = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY;
            double maxY = Double.NEGATIVE_INFINITY;
            java.util.List<Double> angles = new java.util.ArrayList<>();
            for (int i = 0; i < BOUNDS_SAMPLES; i++) {
                angles.add(-half + sweepRad * i / (BOUNDS_SAMPLES - 1));
            }
            for (long k = (long) Math.ceil(-half / (Math.PI / 2)); k * (Math.PI / 2) <= half; k++) {
                angles.add(k * (Math.PI / 2));
            }
            for (double phi : angles) {
                for (double r : new double[] {trimOuterMm, trimInnerMm}) {
                    minX = Math.min(minX, r * Math.sin(phi));
                    minY = Math.min(minY, -r * Math.cos(phi));
                    maxX = Math.max(maxX, r * Math.sin(phi));
                    maxY = Math.max(maxY, -r * Math.cos(phi));
                }
            }
            return new double[] {minX, minY, maxX, maxY};
        }

        @Override
        public double flatWidth() {
            return flatWidth;
        }

        @Override
        public double flatHeight() {
            return flatHeight;
        }

        @Override
        public boolean sector() {
            return true;
        }

        @Override
        public java.util.List<Point> areaSamples() {
            java.util.List<Point> points = new java.util.ArrayList<>();
            double outer = trimOuterMm - SAMPLE_INSET_MM;
            double inner = trimInnerMm + SAMPLE_INSET_MM;
            for (double r : new double[] {outer, inner}) {
                double from = -half + SAMPLE_INSET_MM / r;
                double to = half - SAMPLE_INSET_MM / r;
                for (int i = 0; i <= 32; i++) {
                    points.add(at(r, from + (to - from) * i / 32));
                }
            }
            for (int i = 0; i <= 8; i++) {
                double r = inner + (outer - inner) * i / 8;
                points.add(at(r, -half + SAMPLE_INSET_MM / r));
                points.add(at(r, half - SAMPLE_INSET_MM / r));
            }
            return points;
        }

        private Point at(double r, double phi) {
            return new Point(cx + r * Math.sin(phi), cy - r * Math.cos(phi));
        }

        @Override
        public double uFrom() {
            return 0;
        }

        @Override
        public double uTo() {
            return sweepRad * midRadiusMm;
        }

        @Override
        public double vFrom() {
            return outerRadiusMm - trimOuterMm;
        }

        @Override
        public double vTo() {
            return outerRadiusMm - trimInnerMm;
        }

        @Override
        public Placed toFlat(double u, double v) {
            double phi = u / midRadiusMm - half;
            double r = outerRadiusMm - v;
            return new Placed(cx + r * Math.sin(phi), cy - r * Math.cos(phi), phi);
        }

        @Override
        public Uv toSurface(Point p) {
            double dx = p.x() - cx;
            double dy = cy - p.y();
            return new Uv((Math.atan2(dx, dy) + half) * midRadiusMm, outerRadiusMm - Math.hypot(dx, dy));
        }

        @Override
        public boolean contains(Point p) {
            double dx = p.x() - cx;
            double dy = cy - p.y();
            double r = Math.hypot(dx, dy);
            if (r < trimInnerMm || r > trimOuterMm) {
                return false;
            }
            double phi = Math.atan2(dx, dy);
            return phi >= -half && phi <= half;
        }
    }
}
